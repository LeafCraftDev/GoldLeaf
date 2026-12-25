/*
 * Stateless bounds-checked C11/SIMD kernels for zero-LZ LCAU-1.0 (CausalAstCodec)
 * and LCP-ICD-1.0 (LcpMerkleOctantPool & SEC-DED (72,64)) codecs
 * (goldleaf-ADR-028, goldleaf-ADR-054, goldleaf-ADR-055).
 *
 * Invariants (DSN-1, S-004):
 * - Zero malloc/calloc/free, zero syscalls/I/O, zero locks, zero mutable global/static state.
 * - All scratch and output buffers are caller-owned with explicit capacity validation.
 * - Byte-for-byte identical output to pure-Java reference paths across all ISA tiers.
 */

#include "goldleaf_native.h"

#include <limits.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

/* =========================================================================
 * Constants & Portable Bit Utilities
 * ========================================================================= */

#define GL_LCAU_MAGIC            0x4C434155u
#define GL_LCAU_FORMAT_VERSION   1u
#define GL_LCAU_MODE_MICRO       0
#define GL_LCAU_MODE_CAUSAL      1
#define GL_LCAU_MODE_COLUMNAR    2
#define GL_LCAU_FLAG_STATE_LINK  0x04u
#define GL_LCAU_DEFAULT_MIN_SECY (-4)

#define GL_OP_ATOMIC             0u
#define GL_OP_BOX_FILL           1u
#define GL_OP_RAY_STROKE         2u
#define GL_OP_PISTON_OSC         3u
#define GL_OP_WATER_MIRROR       4u
#define GL_OP_FIXED_POS_BURST    5u
#define GL_OP_BOX_BITMASK        6u
#define GL_OP_LIFTED_RUN         7u

#define GL_RICE_UNARY_CAP        24

#define GL_OCTANT_VOXELS         64
#define GL_SECTION_OCTANTS       64
#define GL_MAX_FLAT_PALETTE      256
#define GL_OCT_ENC_RAW_BITPACK   0u
#define GL_OCT_ENC_MORTON_RLE    1u
#define GL_SEC_MODE_FLAT_PALETTE 2u
#define GL_SEC_MODE_RAW_PACKED   3u

static const int32_t kAxisOrders[6][3] = {
    {1, 2, 0},
    {0, 1, 2},
    {0, 2, 1},
    {1, 0, 2},
    {2, 0, 1},
    {2, 1, 0}
};

static const uint64_t kHammingMasks[7] = {
    0xAB55555556AAAD5BULL,
    0xCD9999999B33366DULL,
    0xF1E1E1E1E3C3C78EULL,
    0x01FE01FE03FC07F0ULL,
    0x01FFFE0003FFF800ULL,
    0x01FFFFFFFC000000ULL,
    0xFE00000000000000ULL
};

static const int8_t kSyndromeToBit[128] = {
     -1,  -1,  -1,   0,  -1,   1,   2,   3,  -1,   4,   5,   6,   7,   8,   9,  10,
     -1,  11,  12,  13,  14,  15,  16,  17,  18,  19,  20,  21,  22,  23,  24,  25,
     -1,  26,  27,  28,  29,  30,  31,  32,  33,  34,  35,  36,  37,  38,  39,  40,
     41,  42,  43,  44,  45,  46,  47,  48,  49,  50,  51,  52,  53,  54,  55,  56,
     -1,  57,  58,  59,  60,  61,  62,  63,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,
     -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,
     -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,
     -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1
};

static const uint32_t kCrc32cTable[256] = {
    0x00000000u, 0xF26B8303u, 0xE13B70F7u, 0x1350F3F4u, 0xC79A971Fu, 0x35F1141Cu, 0x26A1E7E8u, 0xD4CA64EBu,
    0x8AD958CFu, 0x78B2DBCCu, 0x6BE22838u, 0x9989AB3Bu, 0x4D43CFD0u, 0xBF284CD3u, 0xAC78BF27u, 0x5E133C24u,
    0x105EC76Fu, 0xE235446Cu, 0xF165B798u, 0x030E349Bu, 0xD7C45070u, 0x25AFD373u, 0x36FF2087u, 0xC494A384u,
    0x9A879FA0u, 0x68EC1CA3u, 0x7BBCEF57u, 0x89D76C54u, 0x5D1D08BFu, 0xAF768BBCu, 0xBC267848u, 0x4E4DFB4Bu,
    0x20BD8EDEu, 0xD2D60DDDu, 0xC186FE29u, 0x33ED7D2Au, 0xE72719C1u, 0x154C9AC2u, 0x061C6936u, 0xF477EA35u,
    0xAA64D611u, 0x580F5512u, 0x4B5FA6E6u, 0xB93425E5u, 0x6DFE410Eu, 0x9F95C20Du, 0x8CC531F9u, 0x7EAEB2FAu,
    0x30E349B1u, 0xC288CAB2u, 0xD1D83946u, 0x23B3BA45u, 0xF779DEAEu, 0x05125DADu, 0x1642AE59u, 0xE4292D5Au,
    0xBA3A117Eu, 0x4851927Du, 0x5B016189u, 0xA96AE28Au, 0x7DA08661u, 0x8FCB0562u, 0x9C9BF696u, 0x6EF07595u,
    0x417B1DBCu, 0xB3109EBFu, 0xA0406D4Bu, 0x522BEE48u, 0x86E18AA3u, 0x748A09A0u, 0x67DAFA54u, 0x95B17957u,
    0xCBA24573u, 0x39C9C670u, 0x2A993584u, 0xD8F2B687u, 0x0C38D26Cu, 0xFE53516Fu, 0xED03A29Bu, 0x1F682198u,
    0x5125DAD3u, 0xA34E59D0u, 0xB01EAA24u, 0x42752927u, 0x96BF4DCCu, 0x64D4CECFu, 0x77843D3Bu, 0x85EFBE38u,
    0xDBFC821Cu, 0x2997011Fu, 0x3AC7F2EBu, 0xC8AC71E8u, 0x1C661503u, 0xEE0D9600u, 0xFD5D65F4u, 0x0F36E6F7u,
    0x61C69362u, 0x93AD1061u, 0x80FDE395u, 0x72966096u, 0xA65C047Du, 0x5437877Eu, 0x4767748Au, 0xB50CF789u,
    0xEB1FCBADu, 0x197448AEu, 0x0A24BB5Au, 0xF84F3859u, 0x2C855CB2u, 0xDEEEDFB1u, 0xCDBE2C45u, 0x3FD5AF46u,
    0x7198540Du, 0x83F3D70Eu, 0x90A324FAu, 0x62C8A7F9u, 0xB602C312u, 0x44694011u, 0x5739B3E5u, 0xA55230E6u,
    0xFB410CC2u, 0x092A8FC1u, 0x1A7A7C35u, 0xE811FF36u, 0x3CDB9BDDu, 0xCEB018DEu, 0xDDE0EB2Au, 0x2F8B6829u,
    0x82F63B78u, 0x709DB87Bu, 0x63CD4B8Fu, 0x91A6C88Cu, 0x456CAC67u, 0xB7072F64u, 0xA457DC90u, 0x563C5F93u,
    0x082F63B7u, 0xFA44E0B4u, 0xE9141340u, 0x1B7F9043u, 0xCFB5F4A8u, 0x3DDE77ABu, 0x2E8E845Fu, 0xDCE5075Cu,
    0x92A8FC17u, 0x60C37F14u, 0x73938CE0u, 0x81F80FE3u, 0x55326B08u, 0xA759E80Bu, 0xB4091BFFu, 0x466298FCu,
    0x1871A4D8u, 0xEA1A27DBu, 0xF94AD42Fu, 0x0B21572Cu, 0xDFEB33C7u, 0x2D80B0C4u, 0x3ED04330u, 0xCCBBC033u,
    0xA24BB5A6u, 0x502036A5u, 0x4370C551u, 0xB11B4652u, 0x65D122B9u, 0x97BAA1BAu, 0x84EA524Eu, 0x7681D14Du,
    0x2892ED69u, 0xDAF96E6Au, 0xC9A99D9Eu, 0x3BC21E9Du, 0xEF087A76u, 0x1D63F975u, 0x0E330A81u, 0xFC588982u,
    0xB21572C9u, 0x407EF1CAu, 0x532E023Eu, 0xA145813Du, 0x758FE5D6u, 0x87E466D5u, 0x94B49521u, 0x66DF1622u,
    0x38CC2A06u, 0xCAA7A905u, 0xD9F75AF1u, 0x2B9CD9F2u, 0xFF56BD19u, 0x0D3D3E1Au, 0x1E6DCDEEu, 0xEC064EEDu,
    0xC38D26C4u, 0x31E6A5C7u, 0x22B65633u, 0xD0DDD530u, 0x0417B1DBu, 0xF67C32D8u, 0xE52CC12Cu, 0x1747422Fu,
    0x49547E0Bu, 0xBB3FFD08u, 0xA86F0EFCu, 0x5A048DFFu, 0x8ECEE914u, 0x7CA56A17u, 0x6FF599E3u, 0x9D9E1AE0u,
    0xD3D3E1ABu, 0x21B862A8u, 0x32E8915Cu, 0xC083125Fu, 0x144976B4u, 0xE622F5B7u, 0xF5720643u, 0x07198540u,
    0x590AB964u, 0xAB613A67u, 0xB831C993u, 0x4A5A4A90u, 0x9E902E7Bu, 0x6CFBAD78u, 0x7FAB5E8Cu, 0x8DC0DD8Fu,
    0xE330A81Au, 0x115B2B19u, 0x020BD8EDu, 0xF0605BEEu, 0x24AA3F05u, 0xD6C1BC06u, 0xC5914FF2u, 0x37FACCF1u,
    0x69E9F0D5u, 0x9B8273D6u, 0x88D28022u, 0x7AB90321u, 0xAE7367CAu, 0x5C18E4C9u, 0x4F48173Du, 0xBD23943Eu,
    0xF36E6F75u, 0x0105EC76u, 0x12551F82u, 0xE03E9C81u, 0x34F4F86Au, 0xC69F7B69u, 0xD5CF889Du, 0x27A40B9Eu,
    0x79B737BAu, 0x8BDCB4B9u, 0x988C474Du, 0x6AE7C44Eu, 0xBE2DA0A5u, 0x4C4623A6u, 0x5F16D052u, 0xAD7D5351u
};

static inline int32_t gl_clz32(uint32_t v) {
#if defined(_MSC_VER)
    unsigned long idx = 0;
    return _BitScanReverse(&idx, v) ? (31 - (int32_t)idx) : 32;
#else
    return v == 0u ? 32 : (int32_t)__builtin_clz(v);
#endif
}

static inline int32_t gl_clz64(uint64_t v) {
#if defined(_MSC_VER)
    unsigned long idx = 0;
    return _BitScanReverse64(&idx, v) ? (63 - (int32_t)idx) : 64;
#else
    return v == 0ULL ? 64 : (int32_t)__builtin_clzll((unsigned long long)v);
#endif
}

static inline int32_t gl_bits_required(int32_t cardinality) {
    if (cardinality <= 1) {
        return 0;
    }
    return 32 - gl_clz32((uint32_t)(cardinality - 1));
}

static inline uint32_t gl_zz32(int32_t v) {
    return ((uint32_t)v << 1) ^ (uint32_t)(v < 0 ? ~0u : 0u);
}

static inline uint64_t gl_zz64(int64_t v) {
    return ((uint64_t)v << 1) ^ (uint64_t)(v < 0 ? ~0ULL : 0ULL);
}

static inline int32_t gl_floor_div16(int32_t y) {
    const int32_t q = y / 16;
    const int32_t r = y % 16;
    return r < 0 ? (q - 1) : q;
}

static inline uint64_t gl_uabs64(int64_t v) {
    return v < 0 ? (uint64_t)(0ULL - (uint64_t)v) : (uint64_t)v;
}

static inline int64_t gl_sub64(int64_t a, int64_t b) {
    return (int64_t)((uint64_t)a - (uint64_t)b);
}

static inline int32_t gl_sub32(int32_t a, int32_t b) {
    return (int32_t)((uint32_t)a - (uint32_t)b);
}

static inline uint32_t gl_crc32c_scalar(const uint8_t* data, int32_t len) {
    uint32_t crc = 0xFFFFFFFFu;
    for (int32_t i = 0; i < len; i++) {
        crc = kCrc32cTable[(crc ^ data[i]) & 0xFFu] ^ (crc >> 8);
    }
    return crc ^ 0xFFFFFFFFu;
}

static inline uint32_t gl_crc32c_dispatch(const uint8_t* data, int32_t len, int32_t isa) {
#if defined(__x86_64__) || defined(_M_X64)
    if (isa >= GL_ISA_AVX512) {
        return gl_crc32c_avx512(data, len);
    }
    if (isa >= GL_ISA_AVX2) {
        return gl_crc32c_avx2(data, len);
    }
#else
    (void)isa;
#endif
    return gl_crc32c_scalar(data, len);
}

/* =========================================================================
 * Bounded Byte & VarInt Writers / Readers (Zero Overflow)
 * ========================================================================= */

typedef struct {
    uint8_t* buf;
    int32_t  cap;
    int32_t  pos;
    int32_t  overflow;
} GlByteWriter;

static inline void gl_byw_init(GlByteWriter* w, uint8_t* buf, int32_t cap) {
    w->buf = buf;
    w->cap = cap;
    w->pos = 0;
    w->overflow = 0;
}

static inline void gl_byw_u8(GlByteWriter* w, uint8_t v) {
    if (GL_UNLIKELY(w->pos >= w->cap)) {
        w->overflow = 1;
        return;
    }
    w->buf[w->pos++] = v;
}

static inline void gl_byw_le32(GlByteWriter* w, uint32_t v) {
    if (GL_UNLIKELY(w->pos > w->cap - 4)) {
        w->overflow = 1;
        return;
    }
    w->buf[w->pos++] = (uint8_t)(v & 0xFFu);
    w->buf[w->pos++] = (uint8_t)((v >> 8) & 0xFFu);
    w->buf[w->pos++] = (uint8_t)((v >> 16) & 0xFFu);
    w->buf[w->pos++] = (uint8_t)((v >> 24) & 0xFFu);
}

static inline void gl_byw_le64(GlByteWriter* w, uint64_t v) {
    if (GL_UNLIKELY(w->pos > w->cap - 8)) {
        w->overflow = 1;
        return;
    }
    for (int32_t b = 0; b < 8; b++) {
        w->buf[w->pos++] = (uint8_t)((v >> (uint32_t)(b * 8)) & 0xFFu);
    }
}

static inline void gl_byw_bytes(GlByteWriter* w, const uint8_t* src, int32_t len) {
    if (len <= 0) {
        return;
    }
    if (GL_UNLIKELY(w->pos > w->cap - len)) {
        w->overflow = 1;
        return;
    }
    memcpy(w->buf + w->pos, src, (size_t)len);
    w->pos += len;
}

static inline void gl_byw_varint(GlByteWriter* w, uint32_t v) {
    while ((v & ~0x7Fu) != 0u) {
        gl_byw_u8(w, (uint8_t)((v & 0x7Fu) | 0x80u));
        v >>= 7;
    }
    gl_byw_u8(w, (uint8_t)(v & 0x7Fu));
}

static inline void gl_byw_zz_varint(GlByteWriter* w, int32_t v) {
    gl_byw_varint(w, gl_zz32(v));
}

static inline void gl_byw_varlong(GlByteWriter* w, uint64_t v) {
    while ((v & ~0x7FULL) != 0ULL) {
        gl_byw_u8(w, (uint8_t)((v & 0x7FULL) | 0x80ULL));
        v >>= 7;
    }
    gl_byw_u8(w, (uint8_t)(v & 0x7FULL));
}

static inline void gl_byw_zz_varlong(GlByteWriter* w, int64_t v) {
    gl_byw_varlong(w, gl_zz64(v));
}

static inline int32_t gl_read_varint(const uint8_t* buf, int32_t len, int32_t* io_pos, int32_t* out_val) {
    uint32_t res = 0u;
    int32_t shift = 0;
    while (shift < 35) {
        if (*io_pos >= len) {
            return GL_ERR_CORRUPT;
        }
        const uint32_t b = (uint32_t)buf[(*io_pos)++];
        res |= (b & 0x7Fu) << (uint32_t)shift;
        if ((b & 0x80u) == 0u) {
            *out_val = (int32_t)res;
            return GL_OK;
        }
        shift += 7;
    }
    return GL_ERR_CORRUPT;
}

/* =========================================================================
 * Fast 64-Bit Accumulator MSB-First BitWriter (Exact Match to BitEntropyCodec)
 * ========================================================================= */

typedef struct {
    uint8_t* buf;
    int32_t  cap;
    int32_t  byte_pos;
    uint64_t acc;
    int32_t  bits;
    int32_t  overflow;
} GlBitWriter;

static inline void gl_bw_init(GlBitWriter* bw, uint8_t* buf, int32_t cap) {
    bw->buf = buf;
    bw->cap = cap;
    bw->byte_pos = 0;
    bw->acc = 0ULL;
    bw->bits = 0;
    bw->overflow = 0;
}

static inline void gl_bw_flush_bytes(GlBitWriter* bw) {
    while (bw->bits >= 8) {
        bw->bits -= 8;
        if (GL_UNLIKELY(bw->byte_pos >= bw->cap)) {
            bw->overflow = 1;
            bw->bits = 0;
            return;
        }
        bw->buf[bw->byte_pos++] = (uint8_t)((bw->acc >> (uint32_t)bw->bits) & 0xFFu);
    }
}

static inline void gl_bw_bit(GlBitWriter* bw, uint32_t bit) {
    bw->acc = (bw->acc << 1) | (uint64_t)(bit & 1u);
    bw->bits++;
    if (bw->bits >= 32) {
        gl_bw_flush_bytes(bw);
    }
}

static inline void gl_bw_bits(GlBitWriter* bw, uint64_t val, int32_t count) {
    if (count <= 0) {
        return;
    }
    if (count > 64) {
        count = 64;
    }
    while (count > 32) {
        const int32_t hi = count - 32;
        if (bw->bits + hi > 56) {
            gl_bw_flush_bytes(bw);
        }
        const uint64_t hi_mask = (1ULL << (uint32_t)hi) - 1ULL;
        bw->acc = (bw->acc << (uint32_t)hi) | ((val >> 32) & hi_mask);
        bw->bits += hi;
        if (bw->bits >= 32) {
            gl_bw_flush_bytes(bw);
        }
        count = 32;
    }
    if (bw->bits + count > 56) {
        gl_bw_flush_bytes(bw);
    }
    const uint64_t mask = (1ULL << (uint32_t)count) - 1ULL;
    bw->acc = (bw->acc << (uint32_t)count) | (val & mask);
    bw->bits += count;
    if (bw->bits >= 32) {
        gl_bw_flush_bytes(bw);
    }
}

static inline int32_t gl_bw_finish(GlBitWriter* bw) {
    gl_bw_flush_bytes(bw);
    if (bw->bits > 0) {
        if (GL_UNLIKELY(bw->byte_pos >= bw->cap)) {
            bw->overflow = 1;
            return -1;
        }
        bw->buf[bw->byte_pos++] = (uint8_t)((bw->acc << (uint32_t)(8 - bw->bits)) & 0xFFu);
        bw->bits = 0;
    }
    return bw->overflow ? -1 : bw->byte_pos;
}

static inline void gl_bw_varint(GlBitWriter* bw, uint32_t v) {
    while ((v & ~0x7Fu) != 0u) {
        gl_bw_bits(bw, (uint64_t)((v & 0x7Fu) | 0x80u), 8);
        v >>= 7;
    }
    gl_bw_bits(bw, (uint64_t)(v & 0x7Fu), 8);
}

static inline void gl_bw_zz_varint(GlBitWriter* bw, int32_t v) {
    gl_bw_varint(bw, gl_zz32(v));
}

static inline void gl_bw_varlong(GlBitWriter* bw, uint64_t v) {
    while ((v & ~0x7FULL) != 0ULL) {
        gl_bw_bits(bw, (v & 0x7FULL) | 0x80ULL, 8);
        v >>= 7;
    }
    gl_bw_bits(bw, v & 0x7FULL, 8);
}

static inline void gl_bw_zz_varlong(GlBitWriter* bw, int64_t v) {
    gl_bw_varlong(bw, gl_zz64(v));
}

static inline void gl_bw_tiered_idx(GlBitWriter* bw, int32_t idx, int32_t dict_size) {
    if (dict_size <= 1) {
        return;
    }
    if (dict_size == 2) {
        gl_bw_bit(bw, (uint32_t)(idx & 1));
        return;
    }
    if (idx == 0) {
        gl_bw_bit(bw, 0u);
    } else if (idx <= 2) {
        gl_bw_bits(bw, 0x4u | (uint32_t)(idx - 1), 3); /* 0b10 followed by 1 bit */
    } else if (idx <= 6) {
        gl_bw_bits(bw, 0x18u | (uint32_t)(idx - 3), 5); /* 0b110 followed by 2 bits */
    } else {
        gl_bw_bits(bw, 0x7u, 3);
        gl_bw_bits(bw, (uint64_t)(uint32_t)idx, gl_bits_required(dict_size));
    }
}

static inline void gl_bw_unsigned_rice(GlBitWriter* bw, uint64_t value, int32_t k) {
    if (value == 0ULL) {
        gl_bw_bit(bw, 0u);
        return;
    }
    const uint64_t shifted = value - 1ULL;
    const uint64_t q = shifted >> (uint32_t)k;
    if (q < (uint64_t)GL_RICE_UNARY_CAP) {
        /* 1 (nonzero) + q ones + 1 zero = (q + 2) bits: ((1 << (q+1)) - 1) << 1 */
        const int32_t unary_bits = (int32_t)q + 2;
        const uint64_t unary_val = (((1ULL << (uint32_t)(q + 1ULL)) - 1ULL) << 1);
        gl_bw_bits(bw, unary_val, unary_bits);
        if (k > 0) {
            gl_bw_bits(bw, shifted & ((1ULL << (uint32_t)k) - 1ULL), k);
        }
    } else {
        /* 1 (nonzero) + 24 ones = 25 ones */
        gl_bw_bits(bw, (1ULL << 25) - 1ULL, 25);
        gl_bw_varlong(bw, shifted);
    }
}

static inline void gl_bw_signed_rice(GlBitWriter* bw, int64_t value, int32_t k) {
    if (value == 0) {
        gl_bw_bit(bw, 0u);
        return;
    }
    gl_bw_unsigned_rice(bw, gl_zz64(value), k);
}

static inline void gl_bw_dict(GlBitWriter* bw, const int32_t* dict, int32_t len) {
    gl_bw_varint(bw, (uint32_t)len);
    for (int32_t i = 0; i < len; i++) {
        gl_bw_zz_varint(bw, dict[i]);
    }
}

/* =========================================================================
 * LCP-ICD-1.0: SEC-DED (72, 64) Batch Encode & Decode
 * ========================================================================= */

static int32_t gl_lcp_secded_encode_batch_scalar(const int64_t* words, int32_t count, uint8_t* out_bytes) {
    for (int32_t i = 0; i < count; i++) {
        const uint64_t w = (uint64_t)words[i];
        uint32_t pbits = 0u;
        for (int32_t p = 0; p < 7; p++) {
            if ((gl_popcount64(w & kHammingMasks[p]) & 1) != 0) {
                pbits |= (1u << (uint32_t)p);
            }
        }
        const uint32_t overall = (uint32_t)((gl_popcount64(w) + gl_popcount32(pbits)) & 1);
        uint8_t* dst = out_bytes + (size_t)i * 9u;
        dst[0] = (uint8_t)(w & 0xFFu);
        dst[1] = (uint8_t)((w >> 8) & 0xFFu);
        dst[2] = (uint8_t)((w >> 16) & 0xFFu);
        dst[3] = (uint8_t)((w >> 24) & 0xFFu);
        dst[4] = (uint8_t)((w >> 32) & 0xFFu);
        dst[5] = (uint8_t)((w >> 40) & 0xFFu);
        dst[6] = (uint8_t)((w >> 48) & 0xFFu);
        dst[7] = (uint8_t)((w >> 56) & 0xFFu);
        dst[8] = (uint8_t)(pbits | (overall << 7));
    }
    return GL_OK;
}

static int32_t gl_lcp_secded_decode_batch_scalar(
    const uint8_t* in_bytes,
    int32_t count,
    int64_t* out_words,
    int32_t* out_corrected1
) {
    int32_t corrected = 0;
    for (int32_t i = 0; i < count; i++) {
        const uint8_t* src = in_bytes + (size_t)i * 9u;
        const uint64_t w =
            ((uint64_t)src[0])
            | (((uint64_t)src[1]) << 8)
            | (((uint64_t)src[2]) << 16)
            | (((uint64_t)src[3]) << 24)
            | (((uint64_t)src[4]) << 32)
            | (((uint64_t)src[5]) << 40)
            | (((uint64_t)src[6]) << 48)
            | (((uint64_t)src[7]) << 56);
        const uint32_t stored = (uint32_t)src[8];
        const uint32_t stored_h = stored & 0x7Fu;
        const uint32_t stored_ov = (stored >> 7) & 1u;
        uint32_t comp_h = 0u;
        for (int32_t p = 0; p < 7; p++) {
            if ((gl_popcount64(w & kHammingMasks[p]) & 1) != 0) {
                comp_h |= (1u << (uint32_t)p);
            }
        }
        const uint32_t syn = stored_h ^ comp_h;
        const uint32_t total_ones = (uint32_t)((gl_popcount64(w) + gl_popcount32(stored_h) + (int32_t)stored_ov) & 1);
        if (syn == 0u && total_ones == 0u) {
            out_words[i] = (int64_t)w;
        } else if (total_ones == 1u) {
            if (syn == 0u || (syn & (syn - 1u)) == 0u) {
                out_words[i] = (int64_t)w;
                corrected++;
            } else {
                const int32_t bit = (syn < 128u) ? (int32_t)kSyndromeToBit[syn] : -1;
                if (bit < 0) {
                    return GL_ERR_CORRUPT;
                }
                out_words[i] = (int64_t)(w ^ (1ULL << (uint32_t)bit));
                corrected++;
            }
        } else {
            return GL_ERR_CORRUPT;
        }
    }
    *out_corrected1 = corrected;
    return GL_OK;
}

GL_EXPORT int32_t gl_lcp_secded_encode_batch(
    const int64_t* words,
    int32_t count,
    uint8_t* out_bytes,
    int32_t out_cap
) {
    if (count < 0 || count > (INT32_MAX / 9)) {
        return GL_ERR_INVALID_ARG;
    }
    if (count == 0) {
        return GL_OK;
    }
    if (words == NULL || out_bytes == NULL) {
        return GL_ERR_NULL;
    }
    if (out_cap < count * 9) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    const int32_t isa = goldleaf_native_active_isa();
#if defined(__x86_64__) || defined(_M_X64)
    if (isa >= GL_ISA_AVX512) {
        return gl_lcp_secded_encode_batch_avx512(words, count, out_bytes);
    }
    if (isa >= GL_ISA_AVX2) {
        return gl_lcp_secded_encode_batch_avx2(words, count, out_bytes);
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (isa >= GL_ISA_NEON) {
        return gl_lcp_secded_encode_batch_neon(words, count, out_bytes);
    }
#else
    (void)isa;
#endif
    return gl_lcp_secded_encode_batch_scalar(words, count, out_bytes);
}

GL_EXPORT int32_t gl_lcp_secded_decode_batch(
    const uint8_t* in_bytes,
    int32_t in_len,
    int32_t count,
    int64_t* out_words,
    int32_t out_cap,
    int32_t* out_corrected1
) {
    if (out_corrected1 == NULL) {
        return GL_ERR_NULL;
    }
    *out_corrected1 = 0;
    if (count < 0 || count > (INT32_MAX / 9)) {
        return GL_ERR_INVALID_ARG;
    }
    if (count == 0) {
        return GL_OK;
    }
    if (in_bytes == NULL || out_words == NULL) {
        return GL_ERR_NULL;
    }
    if (in_len < count * 9) {
        return GL_ERR_BOUNDS;
    }
    if (out_cap < count) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    const int32_t isa = goldleaf_native_active_isa();
#if defined(__x86_64__) || defined(_M_X64)
    if (isa >= GL_ISA_AVX512) {
        return gl_lcp_secded_decode_batch_avx512(in_bytes, count, out_words, out_corrected1);
    }
    if (isa >= GL_ISA_AVX2) {
        return gl_lcp_secded_decode_batch_avx2(in_bytes, count, out_words, out_corrected1);
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (isa >= GL_ISA_NEON) {
        return gl_lcp_secded_decode_batch_neon(in_bytes, count, out_words, out_corrected1);
    }
#else
    (void)isa;
#endif
    return gl_lcp_secded_decode_batch_scalar(in_bytes, count, out_words, out_corrected1);
}

/* =========================================================================
 * LCP-ICD-1.0: 4x4x4 Octant & Flat/Raw Section Kernels
 * ========================================================================= */

static int32_t gl_lcp_pack_flat_octant_scalar(const uint8_t* indices64, int32_t bits, uint8_t* out_packed) {
    const int32_t slice_bytes = (GL_OCTANT_VOXELS * bits + 7) >> 3;
    memset(out_packed, 0, (size_t)slice_bytes);
    uint64_t acc = 0ULL;
    int32_t acc_bits = 0;
    int32_t out_pos = 0;
    for (int32_t m = 0; m < GL_OCTANT_VOXELS; m++) {
        acc |= ((uint64_t)indices64[m]) << (uint32_t)acc_bits;
        acc_bits += bits;
        while (acc_bits >= 8) {
            out_packed[out_pos++] = (uint8_t)(acc & 0xFFu);
            acc >>= 8;
            acc_bits -= 8;
        }
    }
    if (acc_bits > 0) {
        out_packed[out_pos] = (uint8_t)(acc & 0xFFu);
    }
    return GL_OK;
}

static inline void gl_lcp_pack_flat_octant_dispatch(
    const uint8_t* indices64, int32_t bits, uint8_t* out_packed, int32_t isa
) {
#if defined(__x86_64__) || defined(_M_X64)
    if (isa >= GL_ISA_AVX512) {
        gl_lcp_pack_flat_octant_avx512(indices64, bits, out_packed);
        return;
    }
    if (isa >= GL_ISA_AVX2) {
        gl_lcp_pack_flat_octant_avx2(indices64, bits, out_packed);
        return;
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (isa >= GL_ISA_NEON) {
        gl_lcp_pack_flat_octant_neon(indices64, bits, out_packed);
        return;
    }
#else
    (void)isa;
#endif
    gl_lcp_pack_flat_octant_scalar(indices64, bits, out_packed);
}

static int32_t gl_lcp_unpack_flat_octant_scalar(
    const uint8_t* slice,
    int32_t bits,
    const int32_t* palette,
    int32_t pal_len,
    int32_t* out_morton64
) {
    const uint32_t mask = (1u << (uint32_t)bits) - 1u;
    int32_t bit_pos = 0;
    for (int32_t m = 0; m < GL_OCTANT_VOXELS; m++) {
        const int32_t byte_idx = bit_pos >> 3;
        const int32_t shift = bit_pos & 7;
        uint32_t raw = (uint32_t)slice[byte_idx];
        if (shift + bits > 8) {
            raw |= ((uint32_t)slice[byte_idx + 1]) << 8;
        }
        const uint32_t idx = (raw >> (uint32_t)shift) & mask;
        if (GL_UNLIKELY((int32_t)idx >= pal_len)) {
            return GL_ERR_CORRUPT;
        }
        out_morton64[m] = palette[idx];
        bit_pos += bits;
    }
    return GL_OK;
}

GL_EXPORT int32_t gl_lcp_unpack_flat_octant(
    const uint8_t* slice,
    int32_t slice_len,
    int32_t bits,
    const int32_t* palette,
    int32_t pal_len,
    int32_t* out_morton64,
    int32_t out_len
) {
    if (slice == NULL || palette == NULL || out_morton64 == NULL) {
        return GL_ERR_NULL;
    }
    if (bits < 1 || bits > 8 || pal_len < 1 || pal_len > GL_MAX_FLAT_PALETTE || out_len != GL_OCTANT_VOXELS) {
        return GL_ERR_INVALID_ARG;
    }
    const int32_t needed = (GL_OCTANT_VOXELS * bits + 7) >> 3;
    if (slice_len < needed) {
        return GL_ERR_BOUNDS;
    }
    const int32_t isa = goldleaf_native_active_isa();
#if defined(__x86_64__) || defined(_M_X64)
    if (isa >= GL_ISA_AVX512) {
        return gl_lcp_unpack_flat_octant_avx512(slice, bits, palette, pal_len, out_morton64);
    }
    if (isa >= GL_ISA_AVX2) {
        return gl_lcp_unpack_flat_octant_avx2(slice, bits, palette, pal_len, out_morton64);
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (isa >= GL_ISA_NEON) {
        return gl_lcp_unpack_flat_octant_neon(slice, bits, palette, pal_len, out_morton64);
    }
#else
    (void)isa;
#endif
    return gl_lcp_unpack_flat_octant_scalar(slice, bits, palette, pal_len, out_morton64);
}

GL_EXPORT int32_t gl_lcp_pack_octant64(
    const int32_t* morton64,
    int32_t len,
    uint8_t* out_buf,
    int32_t out_cap,
    int32_t* out_len1
) {
    if (morton64 == NULL || out_buf == NULL || out_len1 == NULL) {
        return GL_ERR_NULL;
    }
    *out_len1 = 0;
    if (len != GL_OCTANT_VOXELS) {
        return GL_ERR_INVALID_ARG;
    }

    int32_t palette[GL_OCTANT_VOXELS];
    int32_t palette_size = 0;
    uint8_t local_indices[GL_OCTANT_VOXELS];
    for (int32_t m = 0; m < GL_OCTANT_VOXELS; m++) {
        const int32_t st = morton64[m];
        int32_t idx = -1;
        for (int32_t p = 0; p < palette_size; p++) {
            if (palette[p] == st) {
                idx = p;
                break;
            }
        }
        if (idx < 0) {
            idx = palette_size;
            palette[palette_size++] = st;
        }
        local_indices[m] = (uint8_t)idx;
    }
    if (palette_size < 2) {
        return GL_ERR_INVALID_ARG;
    }

    int32_t bits = gl_bits_required(palette_size);
    if (bits < 1) {
        bits = 1;
    }
    const int32_t raw_bytes = (GL_OCTANT_VOXELS * bits + 7) >> 3;

    /* Encode Morton RLE candidate on stack (worst-case 64 runs * 2 bytes = 128 B). */
    uint8_t rle_buf[256];
    GlByteWriter rle_w;
    gl_byw_init(&rle_w, rle_buf, (int32_t)sizeof(rle_buf));
    int32_t pos = 0;
    while (pos < GL_OCTANT_VOXELS) {
        const uint8_t sym = local_indices[pos];
        int32_t run = 1;
        while (pos + run < GL_OCTANT_VOXELS && local_indices[pos + run] == sym) {
            run++;
        }
        gl_byw_varint(&rle_w, (uint32_t)run);
        gl_byw_varint(&rle_w, (uint32_t)sym);
        pos += run;
    }

    GlByteWriter out_w;
    gl_byw_init(&out_w, out_buf, out_cap);
    gl_byw_varint(&out_w, (uint32_t)palette_size);
    for (int32_t p = 0; p < palette_size; p++) {
        gl_byw_varint(&out_w, (uint32_t)palette[p]);
    }
    if (rle_w.pos < raw_bytes) {
        gl_byw_u8(&out_w, GL_OCT_ENC_MORTON_RLE);
        gl_byw_varint(&out_w, (uint32_t)rle_w.pos);
        gl_byw_bytes(&out_w, rle_buf, rle_w.pos);
    } else {
        uint8_t packed[64];
        const int32_t isa = goldleaf_native_active_isa();
        gl_lcp_pack_flat_octant_dispatch(local_indices, bits, packed, isa);
        gl_byw_u8(&out_w, GL_OCT_ENC_RAW_BITPACK);
        gl_byw_bytes(&out_w, packed, raw_bytes);
    }
    if (out_w.overflow) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    *out_len1 = out_w.pos;
    return GL_OK;
}

GL_EXPORT int32_t gl_lcp_unpack_octant64(
    const uint8_t* payload,
    int32_t payload_len,
    int32_t* out_morton64,
    int32_t out_len
) {
    if (payload == NULL || out_morton64 == NULL) {
        return GL_ERR_NULL;
    }
    if (out_len != GL_OCTANT_VOXELS) {
        return GL_ERR_INVALID_ARG;
    }
    if (payload_len <= 0) {
        return GL_ERR_CORRUPT;
    }
    int32_t pos = 0;
    int32_t palette_size = 0;
    if (gl_read_varint(payload, payload_len, &pos, &palette_size) != GL_OK) {
        return GL_ERR_CORRUPT;
    }
    if (palette_size < 2 || palette_size > GL_OCTANT_VOXELS) {
        return GL_ERR_CORRUPT;
    }
    int32_t palette[GL_OCTANT_VOXELS];
    for (int32_t p = 0; p < palette_size; p++) {
        if (gl_read_varint(payload, payload_len, &pos, &palette[p]) != GL_OK) {
            return GL_ERR_CORRUPT;
        }
    }
    if (pos >= payload_len) {
        return GL_ERR_CORRUPT;
    }
    const uint8_t enc_mode = payload[pos++];
    if (enc_mode == GL_OCT_ENC_MORTON_RLE) {
        int32_t rle_len = 0;
        if (gl_read_varint(payload, payload_len, &pos, &rle_len) != GL_OK) {
            return GL_ERR_CORRUPT;
        }
        if (rle_len < 0 || rle_len > payload_len - pos) {
            return GL_ERR_CORRUPT;
        }
        const int32_t end_pos = pos + rle_len;
        int32_t cursor = 0;
        while (cursor < GL_OCTANT_VOXELS) {
            if (pos >= end_pos) {
                return GL_ERR_CORRUPT;
            }
            int32_t run = 0;
            int32_t sym = 0;
            if (gl_read_varint(payload, end_pos, &pos, &run) != GL_OK
                || gl_read_varint(payload, end_pos, &pos, &sym) != GL_OK) {
                return GL_ERR_CORRUPT;
            }
            if (run < 1 || run > GL_OCTANT_VOXELS - cursor || sym < 0 || sym >= palette_size) {
                return GL_ERR_CORRUPT;
            }
            const int32_t st = palette[sym];
            for (int32_t k = 0; k < run; k++) {
                out_morton64[cursor++] = st;
            }
        }
        return GL_OK;
    }
    if (enc_mode == GL_OCT_ENC_RAW_BITPACK) {
        int32_t bits = gl_bits_required(palette_size);
        if (bits < 1) {
            bits = 1;
        }
        const int32_t raw_bytes = (GL_OCTANT_VOXELS * bits + 7) >> 3;
        if (payload_len - pos < raw_bytes) {
            return GL_ERR_CORRUPT;
        }
        return gl_lcp_unpack_flat_octant(
            payload + pos, raw_bytes, bits, palette, palette_size, out_morton64, GL_OCTANT_VOXELS
        );
    }
    return GL_ERR_CORRUPT;
}

static int32_t gl_write_secded_blob(GlByteWriter* out, const uint8_t* ctrl, int32_t ctrl_len) {
    const int32_t data_words = (ctrl_len + 7) >> 3;
    const int32_t total_words = 1 + data_words;
    if (total_words > 256) {
        return GL_ERR_INVALID_ARG;
    }
    int64_t words[256];
    words[0] = (int64_t)(uint32_t)ctrl_len;
    int32_t pos = 0;
    for (int32_t w_idx = 1; w_idx < total_words; w_idx++) {
        uint64_t w = 0ULL;
        for (int32_t b = 0; b < 8 && pos < ctrl_len; b++, pos++) {
            w |= ((uint64_t)ctrl[pos]) << (uint32_t)(b * 8);
        }
        words[w_idx] = (int64_t)w;
    }
    const int32_t needed = total_words * 9;
    if (out->pos > out->cap - needed) {
        out->overflow = 1;
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    const int32_t rc = gl_lcp_secded_encode_batch(words, total_words, out->buf + out->pos, out->cap - out->pos);
    if (rc != GL_OK) {
        return rc;
    }
    out->pos += needed;
    return GL_OK;
}

GL_EXPORT int32_t gl_lcp_pack_flat_section(
    const int32_t* morton4096,
    int32_t len,
    int64_t merkle_hash,
    uint8_t* out_buf,
    int32_t out_cap,
    int32_t* out_len1
) {
    if (morton4096 == NULL || out_buf == NULL || out_len1 == NULL) {
        return GL_ERR_NULL;
    }
    *out_len1 = 0;
    if (len != GOLDLEAF_SECTION_VOXELS) {
        return GL_ERR_INVALID_ARG;
    }

    /* Stack open-addressing hash table (1024 slots) preserving exact first-seen palette order. */
    int32_t ht_keys[1024];
    uint16_t ht_vals[1024];
    memset(ht_vals, 0, sizeof(ht_vals));
    int32_t palette[GL_MAX_FLAT_PALETTE];
    int32_t palette_size = 0;
    uint8_t idx4096[GOLDLEAF_SECTION_VOXELS];

    for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        const int32_t st = morton4096[i];
        uint32_t slot = (((uint32_t)st * 2654435761u) >> 22) & 1023u;
        for (;;) {
            const uint16_t v = ht_vals[slot];
            if (v == 0u) {
                if (palette_size >= GL_MAX_FLAT_PALETTE) {
                    *out_len1 = 0;
                    return GL_OK; /* Ineligible (> 256 states) */
                }
                palette[palette_size] = st;
                ht_keys[slot] = st;
                ht_vals[slot] = (uint16_t)(palette_size + 1);
                idx4096[i] = (uint8_t)palette_size;
                palette_size++;
                break;
            }
            if (ht_keys[slot] == st) {
                idx4096[i] = (uint8_t)(v - 1u);
                break;
            }
            slot = (slot + 1u) & 1023u;
        }
    }
    if (palette_size < 2) {
        *out_len1 = 0;
        return GL_OK;
    }

    int32_t bits = gl_bits_required(palette_size);
    if (bits < 1) {
        bits = 1;
    }
    const int32_t slice_bytes = (GL_OCTANT_VOXELS * bits + 7) >> 3;

    uint8_t ctrl_buf[1408];
    GlByteWriter ctrl_w;
    gl_byw_init(&ctrl_w, ctrl_buf, (int32_t)sizeof(ctrl_buf));
    gl_byw_u8(&ctrl_w, GL_SEC_MODE_FLAT_PALETTE);
    gl_byw_le64(&ctrl_w, (uint64_t)merkle_hash);
    gl_byw_varint(&ctrl_w, (uint32_t)palette_size);
    for (int32_t p = 0; p < palette_size; p++) {
        gl_byw_varint(&ctrl_w, (uint32_t)palette[p]);
    }

    GlByteWriter out_w;
    gl_byw_init(&out_w, out_buf, out_cap);
    const int32_t sd_rc = gl_write_secded_blob(&out_w, ctrl_buf, ctrl_w.pos);
    if (sd_rc != GL_OK) {
        return sd_rc;
    }

    const int32_t isa = goldleaf_native_active_isa();
    uint8_t packed[64];
    for (int32_t oct = 0; oct < GL_SECTION_OCTANTS; oct++) {
        gl_lcp_pack_flat_octant_dispatch(idx4096 + (oct << 6), bits, packed, isa);
        const uint32_t crc = gl_crc32c_dispatch(packed, slice_bytes, isa);
        gl_byw_le32(&out_w, crc);
        gl_byw_bytes(&out_w, packed, slice_bytes);
    }
    if (out_w.overflow) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    *out_len1 = out_w.pos;
    return GL_OK;
}

GL_EXPORT int32_t gl_lcp_pack_raw_section(
    const int32_t* morton4096,
    int32_t len,
    int64_t merkle_hash,
    uint8_t* out_buf,
    int32_t out_cap,
    int32_t* out_len1
) {
    if (morton4096 == NULL || out_buf == NULL || out_len1 == NULL) {
        return GL_ERR_NULL;
    }
    *out_len1 = 0;
    if (len != GOLDLEAF_SECTION_VOXELS) {
        return GL_ERR_INVALID_ARG;
    }

    int32_t min_state = morton4096[0];
    int32_t max_state = morton4096[0];
    for (int32_t i = 1; i < GOLDLEAF_SECTION_VOXELS; i++) {
        const int32_t st = morton4096[i];
        if (st < min_state) min_state = st;
        if (st > max_state) max_state = st;
    }
    const int64_t range = (int64_t)max_state - (int64_t)min_state;
    int32_t bit_width = (range <= 0) ? 1 : (64 - gl_clz64((uint64_t)range));
    if (bit_width > 32) {
        bit_width = 32;
    }
    const int32_t slice_bytes = (GL_OCTANT_VOXELS * bit_width + 7) >> 3;

    uint8_t ctrl_buf[32];
    GlByteWriter ctrl_w;
    gl_byw_init(&ctrl_w, ctrl_buf, (int32_t)sizeof(ctrl_buf));
    gl_byw_u8(&ctrl_w, GL_SEC_MODE_RAW_PACKED);
    gl_byw_le64(&ctrl_w, (uint64_t)merkle_hash);
    gl_byw_zz_varint(&ctrl_w, min_state);
    gl_byw_u8(&ctrl_w, (uint8_t)(bit_width & 0xFF));

    GlByteWriter out_w;
    gl_byw_init(&out_w, out_buf, out_cap);
    const int32_t sd_rc = gl_write_secded_blob(&out_w, ctrl_buf, ctrl_w.pos);
    if (sd_rc != GL_OK) {
        return sd_rc;
    }

    const int32_t isa = goldleaf_native_active_isa();
    uint8_t packed[256];
    for (int32_t oct = 0; oct < GL_SECTION_OCTANTS; oct++) {
        const int32_t* base = morton4096 + (oct << 6);
        uint64_t acc = 0ULL;
        int32_t acc_bits = 0;
        int32_t out_pos = 0;
        for (int32_t m = 0; m < GL_OCTANT_VOXELS; m++) {
            const uint32_t delta = (uint32_t)gl_sub32(base[m], min_state);
            acc |= ((uint64_t)delta) << (uint32_t)acc_bits;
            acc_bits += bit_width;
            while (acc_bits >= 8) {
                packed[out_pos++] = (uint8_t)(acc & 0xFFu);
                acc >>= 8;
                acc_bits -= 8;
            }
        }
        if (acc_bits > 0) {
            packed[out_pos++] = (uint8_t)(acc & 0xFFu);
        }
        while (out_pos < slice_bytes) {
            packed[out_pos++] = 0u;
        }
        const uint32_t crc = gl_crc32c_dispatch(packed, slice_bytes, isa);
        gl_byw_le32(&out_w, crc);
        gl_byw_bytes(&out_w, packed, slice_bytes);
    }
    if (out_w.overflow) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    *out_len1 = out_w.pos;
    return GL_OK;
}

/* =========================================================================
 * LCAU-1.0: Scratch-Allocated Open-Addressing Frequency Dict + Heapsort
 * ========================================================================= */

typedef struct {
    int32_t key;
    int32_t freq;
} GlKeyFreq;

static void* gl_scratch_alloc(uint8_t* scratch, int32_t cap, int32_t* io_off, int32_t bytes, int32_t align) {
    int32_t off = *io_off;
    const int32_t mask = align - 1;
    off = (off + mask) & ~mask;
    if (bytes < 0 || off > cap - bytes) {
        return NULL;
    }
    *io_off = off + bytes;
    return scratch + off;
}

static inline int32_t gl_next_pow2_i32(int32_t min_val) {
    int32_t p = 16;
    while (p < min_val && p < (1 << 28)) {
        p <<= 1;
    }
    return p;
}

static inline void gl_ht_inc(int32_t* keys, int32_t* vals, uint32_t mask, int32_t key, int32_t* io_unique) {
    uint32_t slot = ((uint32_t)key * 2654435761u) & mask;
    for (;;) {
        const int32_t c = vals[slot];
        if (c == 0) {
            keys[slot] = key;
            vals[slot] = 1;
            (*io_unique)++;
            return;
        }
        if (keys[slot] == key) {
            vals[slot] = c + 1;
            return;
        }
        slot = (slot + 1u) & mask;
    }
}

static inline int32_t gl_ht_lookup(const int32_t* keys, const int32_t* vals, uint32_t mask, int32_t key) {
    uint32_t slot = ((uint32_t)key * 2654435761u) & mask;
    for (;;) {
        const int32_t v = vals[slot];
        if (v == 0) {
            return 0;
        }
        if (keys[slot] == key) {
            return v - 1;
        }
        slot = (slot + 1u) & mask;
    }
}

/* Returns 1 if a should come AFTER b in final sorted order (max-heap comparator):
 * final order is descending freq, ascending key (exact match to CausalAstCodec#buildRankedDict). */
static inline int32_t gl_kf_after(GlKeyFreq a, GlKeyFreq b) {
    if (a.freq != b.freq) {
        return a.freq < b.freq;
    }
    return a.key > b.key;
}

static void gl_heapsort_kf(GlKeyFreq* arr, int32_t n) {
    if (n <= 1) {
        return;
    }
    for (int32_t start = (n - 2) / 2; start >= 0; start--) {
        int32_t root = start;
        while (root * 2 + 1 < n) {
            int32_t child = root * 2 + 1;
            if (child + 1 < n && gl_kf_after(arr[child + 1], arr[child])) {
                child++;
            }
            if (gl_kf_after(arr[child], arr[root])) {
                const GlKeyFreq tmp = arr[root];
                arr[root] = arr[child];
                arr[child] = tmp;
                root = child;
            } else {
                break;
            }
        }
    }
    for (int32_t end = n - 1; end > 0; end--) {
        const GlKeyFreq tmp = arr[end];
        arr[end] = arr[0];
        arr[0] = tmp;
        int32_t root = 0;
        while (root * 2 + 1 < end) {
            int32_t child = root * 2 + 1;
            if (child + 1 < end && gl_kf_after(arr[child + 1], arr[child])) {
                child++;
            }
            if (gl_kf_after(arr[child], arr[root])) {
                const GlKeyFreq s = arr[root];
                arr[root] = arr[child];
                arr[child] = s;
                root = child;
            } else {
                break;
            }
        }
    }
}

static int32_t gl_finalize_ranked_dict(
    int32_t* ht_keys,
    int32_t* ht_vals,
    int32_t ht_cap,
    GlKeyFreq* sort_buf,
    int32_t* out_dict
) {
    int32_t count = 0;
    for (int32_t i = 0; i < ht_cap; i++) {
        if (ht_vals[i] > 0) {
            sort_buf[count].key = ht_keys[i];
            sort_buf[count].freq = ht_vals[i];
            count++;
        }
    }
    gl_heapsort_kf(sort_buf, count);
    memset(ht_vals, 0, (size_t)ht_cap * sizeof(int32_t));
    const uint32_t mask = (uint32_t)(ht_cap - 1);
    for (int32_t r = 0; r < count; r++) {
        const int32_t k = sort_buf[r].key;
        out_dict[r] = k;
        uint32_t slot = ((uint32_t)k * 2654435761u) & mask;
        while (ht_vals[slot] != 0) {
            slot = (slot + 1u) & mask;
        }
        ht_keys[slot] = k;
        ht_vals[slot] = r + 1;
    }
    return count;
}

/* =========================================================================
 * LCAU-1.0: SoA Context & All 7 Causal AST Detectors + Writers
 * ========================================================================= */

typedef struct {
    int32_t        n;
    const int64_t* ticks;
    const int32_t* xs;
    const int32_t* ys;
    const int32_t* zs;
    const int32_t* actors;
    const uint8_t* actions;
    const int32_t* old_states;
    const int32_t* new_states;
    const int32_t* amounts;
    const int32_t* meta_ids;
    const int64_t* cause_ids;
    const uint8_t* elide_old;
    const uint8_t* elide_new;
    int32_t        state_linked;

    const int32_t* actor_ranks;
    const int32_t* old_ranks;
    const int32_t* new_ranks;
    const int32_t* meta_ranks;
    int32_t        actor_size;
    int32_t        state_size;
    int32_t        meta_size;
} GlLcauSoa;

static inline int32_t gl_is_voxel_action(uint8_t a) {
    return a == 0u || a == 1u || a == 2u;
}

static inline int32_t gl_choose_rice_k(uint64_t abs_sum, int32_t n) {
    if (n <= 0 || abs_sum == 0ULL) {
        return 0;
    }
    uint64_t avg_zz = (abs_sum * 2ULL) / (uint64_t)n;
    if (avg_zz < 1ULL) {
        avg_zz = 1ULL;
    }
    int32_t k = 63 - gl_clz64(avg_zz);
    if (k < 0) k = 0;
    if (k > 7) k = 7;
    return k;
}

static inline int32_t gl_tiered_bit_cost(int32_t idx, int32_t dict_size, int32_t fixed_bits) {
    if (dict_size <= 1) return 0;
    if (dict_size == 2) return 1;
    if (idx == 0) return 1;
    if (idx <= 2) return 3;
    if (idx <= 6) return 5;
    return 3 + fixed_bits;
}

/* ---- 1. OP_PISTON_OSC ---- */

static int32_t gl_detect_piston_osc_end(const GlLcauSoa* s, int32_t start) {
    if (start + 4 > s->n) {
        return start;
    }
    const int32_t s1 = start + 1;
    if (s->xs[start] != s->xs[s1]
        || s->ys[start] != s->ys[s1]
        || s->zs[start] != s->zs[s1]
        || s->actors[start] != s->actors[s1]
        || s->actions[start] != s->actions[s1]
        || s->cause_ids[start] != s->cause_ids[s1]
        || s->amounts[start] != s->amounts[s1]
        || s->meta_ids[start] != s->meta_ids[s1]
        || (s->old_states[start] == s->old_states[s1] && s->new_states[start] == s->new_states[s1])) {
        return start;
    }
    int32_t end = start + 2;
    while (end < s->n && (end - start) < 2048) {
        const int32_t ref = (((end - start) & 1) == 0) ? start : s1;
        if (s->xs[end] != s->xs[start]
            || s->ys[end] != s->ys[start]
            || s->zs[end] != s->zs[start]
            || s->actors[end] != s->actors[start]
            || s->actions[end] != s->actions[start]
            || s->cause_ids[end] != s->cause_ids[start]
            || s->amounts[end] != s->amounts[start]
            || s->meta_ids[end] != s->meta_ids[start]
            || s->old_states[end] != s->old_states[ref]
            || s->new_states[end] != s->new_states[ref]
            || (s->elide_old[end] != 0u) != (s->elide_old[ref] != 0u)
            || (s->elide_new[end] != 0u) != (s->elide_new[ref] != 0u)) {
            break;
        }
        end++;
    }
    return end;
}

static int64_t gl_write_piston_osc(GlBitWriter* bw, const GlLcauSoa* s, int32_t start, int32_t end, int64_t prev_tick) {
    const int32_t s1 = start + 1;
    const int32_t m = end - start;
    const int64_t step_tick = gl_sub64(s->ticks[s1], s->ticks[start]);
    int32_t const_dt = 1;
    for (int32_t i = start + 2; i < end; i++) {
        if (gl_sub64(s->ticks[i], s->ticks[i - 1]) != step_tick) {
            const_dt = 0;
            break;
        }
    }
    gl_bw_bits(bw, (uint64_t)(s->actions[start] & 15u), 4);
    if (s->state_linked) {
        gl_bw_bit(bw, s->elide_old[start] ? 1u : 0u);
        gl_bw_bit(bw, s->elide_new[start] ? 1u : 0u);
        gl_bw_bit(bw, s->elide_old[s1] ? 1u : 0u);
        gl_bw_bit(bw, s->elide_new[s1] ? 1u : 0u);
    }
    gl_bw_bit(bw, s->meta_ids[start] != 0 ? 1u : 0u);
    gl_bw_bit(bw, s->amounts[start] != 0 ? 1u : 0u);
    gl_bw_bit(bw, s->cause_ids[start] != 0 ? 1u : 0u);
    gl_bw_bit(bw, (uint32_t)const_dt);
    gl_bw_varint(bw, (uint32_t)m);
    gl_bw_tiered_idx(bw, s->actor_ranks[start], s->actor_size);
    if (s->cause_ids[start] != 0) {
        gl_bw_zz_varlong(bw, s->cause_ids[start]);
    }
    gl_bw_bits(bw, (uint64_t)(s->xs[start] & 15), 4);
    gl_bw_signed_rice(bw, (int64_t)s->ys[start] - 64, 5);
    gl_bw_bits(bw, (uint64_t)(s->zs[start] & 15), 4);
    if (!s->elide_old[start]) gl_bw_tiered_idx(bw, s->old_ranks[start], s->state_size);
    if (!s->elide_new[start]) gl_bw_tiered_idx(bw, s->new_ranks[start], s->state_size);
    if (!s->elide_old[s1]) gl_bw_tiered_idx(bw, s->old_ranks[s1], s->state_size);
    if (!s->elide_new[s1]) gl_bw_tiered_idx(bw, s->new_ranks[s1], s->state_size);
    if (s->meta_ids[start] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[start], s->meta_size);
    if (s->amounts[start] != 0) gl_bw_signed_rice(bw, (int64_t)s->amounts[start], 2);
    gl_bw_signed_rice(bw, gl_sub64(s->ticks[start], prev_tick), 2);
    if (const_dt) {
        gl_bw_signed_rice(bw, step_tick, 1);
    } else {
        int64_t pt = s->ticks[start];
        for (int32_t i = start + 1; i < end; i++) {
            const int64_t t = s->ticks[i];
            gl_bw_signed_rice(bw, gl_sub64(t, pt), 1);
            pt = t;
        }
    }
    return s->ticks[end - 1];
}

/* ---- 1b. PERIODIC_CYCLE (Multi-Block Redstone Clock, GL_OP_PISTON_OSC sentinel m=0) ---- */

typedef struct GlPeriodicCycleMatch {
    int32_t cycle_len;
    int32_t repeat_count;
    int64_t period_ticks;
} GlPeriodicCycleMatch;

static inline int32_t gl_same_cycle_event(const GlLcauSoa* s, int32_t a, int32_t b) {
    return s->xs[a] == s->xs[b]
        && s->ys[a] == s->ys[b]
        && s->zs[a] == s->zs[b]
        && s->actors[a] == s->actors[b]
        && s->actions[a] == s->actions[b]
        && s->old_states[a] == s->old_states[b]
        && s->new_states[a] == s->new_states[b]
        && s->amounts[a] == s->amounts[b]
        && s->cause_ids[a] == s->cause_ids[b]
        && s->meta_ids[a] == s->meta_ids[b]
        && (s->elide_old[a] != 0u) == (s->elide_old[b] != 0u)
        && (s->elide_new[a] != 0u) == (s->elide_new[b] != 0u);
}

static int32_t gl_detect_periodic_cycle(const GlLcauSoa* s, int32_t start, GlPeriodicCycleMatch* out) {
    const int32_t avail = s->n - start;
    if (avail < 6) {
        return 0;
    }
    const int32_t max_k = (avail / 2 < 32) ? (avail / 2) : 32;
    for (int32_t k = 2; k <= max_k; k++) {
        const int32_t min_rep = (k == 2) ? 3 : 2;
        if (k * min_rep > avail) {
            break;
        }
        if (!gl_same_cycle_event(s, start, start + k)) {
            continue;
        }
        const int64_t period = gl_sub64(s->ticks[start + k], s->ticks[start]);
        if (period < 0) {
            continue;
        }
        const int32_t cap_r = 4096 / k;
        const int32_t avail_r = avail / k;
        const int32_t max_r = cap_r < avail_r ? cap_r : avail_r;
        int32_t repeats = 1;
        for (int32_t r = 1; r < max_r; r++) {
            const int32_t base = start + r * k;
            if (gl_sub64(s->ticks[base], s->ticks[base - k]) != period) {
                break;
            }
            int32_t ok = 1;
            for (int32_t j = 0; j < k; j++) {
                if (!gl_same_cycle_event(s, start + j, base + j)) {
                    ok = 0;
                    break;
                }
                if (j > 0) {
                    const int64_t exp_dt = gl_sub64(s->ticks[start + j], s->ticks[start + j - 1]);
                    const int64_t act_dt = gl_sub64(s->ticks[base + j], s->ticks[base + j - 1]);
                    if (act_dt != exp_dt) {
                        ok = 0;
                        break;
                    }
                }
            }
            if (!ok) {
                break;
            }
            repeats = r + 1;
        }
        if (repeats >= min_rep && k * repeats >= 6) {
            out->cycle_len = k;
            out->repeat_count = repeats;
            out->period_ticks = period;
            return 1;
        }
    }
    return 0;
}

static int64_t gl_write_periodic_cycle(
    GlBitWriter* bw,
    const GlPeriodicCycleMatch* cyc,
    const GlLcauSoa* s,
    int32_t start,
    int64_t prev_tick
) {
    const int32_t k = cyc->cycle_len;
    const int32_t repeats = cyc->repeat_count;
    gl_bw_bits(bw, 0u, 4);
    if (s->state_linked) {
        gl_bw_bits(bw, 0u, 4);
    }
    gl_bw_bits(bw, 0u, 4);
    gl_bw_varint(bw, 0u); /* m == 0 sentinel -> PERIODIC_CYCLE */

    int32_t shared_actor = 1;
    int32_t shared_action = 1;
    for (int32_t j = 1; j < k; j++) {
        if (s->actors[start + j] != s->actors[start]) shared_actor = 0;
        if (s->actions[start + j] != s->actions[start]) shared_action = 0;
    }
    gl_bw_varint(bw, (uint32_t)k);
    gl_bw_varint(bw, (uint32_t)repeats);
    gl_bw_signed_rice(bw, gl_sub64(s->ticks[start], prev_tick), 2);
    gl_bw_signed_rice(bw, cyc->period_ticks, 2);
    gl_bw_bit(bw, (uint32_t)shared_actor);
    if (shared_actor) {
        gl_bw_tiered_idx(bw, s->actor_ranks[start], s->actor_size);
    }
    gl_bw_bit(bw, (uint32_t)shared_action);
    if (shared_action) {
        gl_bw_bits(bw, (uint64_t)(s->actions[start] & 15u), 4);
    }
    for (int32_t j = 0; j < k; j++) {
        const int32_t idx = start + j;
        if (j > 0) {
            gl_bw_signed_rice(bw, gl_sub64(s->ticks[idx], s->ticks[idx - 1]), 1);
        }
        gl_bw_bits(bw, (uint64_t)(s->xs[idx] & 15), 4);
        gl_bw_signed_rice(bw, (int64_t)s->ys[idx] - 64, 5);
        gl_bw_bits(bw, (uint64_t)(s->zs[idx] & 15), 4);
        if (!shared_actor) {
            gl_bw_tiered_idx(bw, s->actor_ranks[idx], s->actor_size);
        }
        if (!shared_action) {
            gl_bw_bits(bw, (uint64_t)(s->actions[idx] & 15u), 4);
        }
        if (s->state_linked) {
            gl_bw_bit(bw, s->elide_old[idx] ? 1u : 0u);
            gl_bw_bit(bw, s->elide_new[idx] ? 1u : 0u);
        }
        if (!s->elide_old[idx]) {
            gl_bw_tiered_idx(bw, s->old_ranks[idx], s->state_size);
        }
        if (!s->elide_new[idx]) {
            gl_bw_tiered_idx(bw, s->new_ranks[idx], s->state_size);
        }
        gl_bw_bit(bw, s->meta_ids[idx] != 0 ? 1u : 0u);
        if (s->meta_ids[idx] != 0) {
            gl_bw_tiered_idx(bw, s->meta_ranks[idx], s->meta_size);
        }
        gl_bw_bit(bw, s->amounts[idx] != 0 ? 1u : 0u);
        if (s->amounts[idx] != 0) {
            gl_bw_signed_rice(bw, (int64_t)s->amounts[idx], 2);
        }
        gl_bw_bit(bw, s->cause_ids[idx] != 0 ? 1u : 0u);
        if (s->cause_ids[idx] != 0) {
            gl_bw_zz_varlong(bw, s->cause_ids[idx]);
        }
    }
    return s->ticks[start + k * repeats - 1];
}

/* ---- 2. OP_WATER_MIRROR ---- */

static int32_t gl_matches_mirror(const GlLcauSoa* s, int32_t start, int32_t k, int32_t reverse) {
    int32_t multi_coord = 0;
    for (int32_t j = 0; j < k; j++) {
        const int32_t a = start + j;
        if (s->xs[a] != s->xs[start] || s->ys[a] != s->ys[start] || s->zs[a] != s->zs[start]) {
            multi_coord = 1;
        }
        const int32_t b = start + k + (reverse ? (k - 1 - j) : j);
        if (s->actors[a] != s->actors[start]
            || s->actions[a] != s->actions[start]
            || s->cause_ids[a] != s->cause_ids[start]
            || s->actors[b] != s->actors[start]
            || s->actions[b] != s->actions[start]
            || s->cause_ids[b] != s->cause_ids[start]
            || s->xs[a] != s->xs[b]
            || s->ys[a] != s->ys[b]
            || s->zs[a] != s->zs[b]
            || s->old_states[a] != s->new_states[b]
            || s->new_states[a] != s->old_states[b]
            || s->amounts[a] != s->amounts[start]
            || s->amounts[b] != s->amounts[start]
            || s->meta_ids[a] != s->meta_ids[start]
            || s->meta_ids[b] != s->meta_ids[start]
            || s->elide_old[a] != 0u
            || s->elide_new[a] != 0u
            || s->elide_old[b] != 0u
            || s->elide_new[b] != 0u) {
            return 0;
        }
    }
    return multi_coord;
}

static int32_t gl_detect_water_mirror_half(const GlLcauSoa* s, int32_t start) {
    if (start + 6 > s->n) {
        return 0;
    }
    int32_t max_half = (s->n - start) / 2;
    if (max_half > 256) {
        max_half = 256;
    }
    for (int32_t k = 3; k <= max_half; k++) {
        const int32_t mid = start + k;
        if (s->actors[mid] != s->actors[start]
            || s->actions[mid] != s->actions[start]
            || s->cause_ids[mid] != s->cause_ids[start]) {
            break;
        }
        if (gl_matches_mirror(s, start, k, 0) || gl_matches_mirror(s, start, k, 1)) {
            return k;
        }
    }
    return 0;
}

static int64_t gl_write_water_mirror(GlBitWriter* bw, const GlLcauSoa* s, int32_t start, int32_t k, int64_t prev_tick) {
    const int32_t reverse = !gl_matches_mirror(s, start, k, 0);
    int32_t const_old = 1;
    int32_t const_new = 1;
    for (int32_t j = 1; j < k; j++) {
        if (s->old_states[start + j] != s->old_states[start]) const_old = 0;
        if (s->new_states[start + j] != s->new_states[start]) const_new = 0;
    }
    const int32_t first_mirror_src = start + (reverse ? (k - 1) : 0);
    const int64_t mirror_gap = gl_sub64(s->ticks[start + k], s->ticks[first_mirror_src]);
    int32_t const_second_dt = 1;
    for (int32_t j = 1; j < k; j++) {
        const int32_t a_idx = start + (reverse ? (k - 1 - j) : j);
        const int64_t expected = (int64_t)((uint64_t)s->ticks[a_idx] + (uint64_t)mirror_gap);
        if (s->ticks[start + k + j] != expected) {
            const_second_dt = 0;
            break;
        }
    }

    gl_bw_bits(bw, (uint64_t)(s->actions[start] & 15u), 4);
    gl_bw_bit(bw, (uint32_t)reverse);
    gl_bw_bit(bw, (uint32_t)const_old);
    gl_bw_bit(bw, (uint32_t)const_new);
    gl_bw_bit(bw, (uint32_t)const_second_dt);
    gl_bw_bit(bw, s->meta_ids[start] != 0 ? 1u : 0u);
    gl_bw_bit(bw, s->amounts[start] != 0 ? 1u : 0u);
    gl_bw_bit(bw, s->cause_ids[start] != 0 ? 1u : 0u);
    gl_bw_varint(bw, (uint32_t)k);
    gl_bw_tiered_idx(bw, s->actor_ranks[start], s->actor_size);
    if (s->cause_ids[start] != 0) gl_bw_zz_varlong(bw, s->cause_ids[start]);
    if (const_old) gl_bw_tiered_idx(bw, s->old_ranks[start], s->state_size);
    if (const_new) gl_bw_tiered_idx(bw, s->new_ranks[start], s->state_size);
    if (s->meta_ids[start] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[start], s->meta_size);
    if (s->amounts[start] != 0) gl_bw_signed_rice(bw, (int64_t)s->amounts[start], 2);

    int32_t prev_x = s->xs[start] & 15;
    int32_t prev_y = s->ys[start];
    int32_t prev_z = s->zs[start] & 15;
    gl_bw_bits(bw, (uint64_t)prev_x, 4);
    gl_bw_signed_rice(bw, (int64_t)prev_y - 64, 5);
    gl_bw_bits(bw, (uint64_t)prev_z, 4);
    int64_t pt = prev_tick;
    for (int32_t j = 0; j < k; j++) {
        const int32_t idx = start + j;
        gl_bw_signed_rice(bw, gl_sub64(s->ticks[idx], pt), 1);
        pt = s->ticks[idx];
        if (j > 0) {
            const int32_t lx = s->xs[idx] & 15;
            const int32_t lz = s->zs[idx] & 15;
            gl_bw_signed_rice(bw, (int64_t)gl_sub32(lx, prev_x), 1);
            gl_bw_signed_rice(bw, (int64_t)gl_sub32(s->ys[idx], prev_y), 1);
            gl_bw_signed_rice(bw, (int64_t)gl_sub32(lz, prev_z), 1);
            prev_x = lx;
            prev_y = s->ys[idx];
            prev_z = lz;
        }
        if (!const_old) gl_bw_tiered_idx(bw, s->old_ranks[idx], s->state_size);
        if (!const_new) gl_bw_tiered_idx(bw, s->new_ranks[idx], s->state_size);
    }
    if (const_second_dt) {
        gl_bw_signed_rice(bw, mirror_gap, 2);
    } else {
        for (int32_t j = 0; j < k; j++) {
            const int64_t t = s->ticks[start + k + j];
            gl_bw_signed_rice(bw, gl_sub64(t, pt), 1);
            pt = t;
        }
    }
    return s->ticks[start + 2 * k - 1];
}

/* ---- Causal Run Boundary ---- */

static int32_t gl_find_causal_run_end(const GlLcauSoa* s, int32_t start) {
    int32_t end = start + 1;
    const int64_t first_cause = s->cause_ids[start];
    const int32_t first_actor = s->actors[start];
    const uint8_t first_act = s->actions[start];
    const int32_t first_meta = s->meta_ids[start];
    const uint8_t first_eo = s->elide_old[start] != 0u ? 1u : 0u;
    const uint8_t first_en = s->elide_new[start] != 0u ? 1u : 0u;

    while (end < s->n && (end - start) < 4096) {
        const int32_t same_root =
            first_cause != 0
            && s->cause_ids[end] == first_cause
            && s->actors[end] == first_actor
            && s->actions[end] == first_act;
        const int32_t same_unrooted =
            first_cause == 0
            && s->cause_ids[end] == 0
            && s->actors[end] == first_actor
            && s->actions[end] == first_act
            && gl_uabs64(gl_sub64(s->ticks[end], s->ticks[end - 1])) <= 4ULL
            && s->meta_ids[end] == first_meta;
        if (!same_root && !same_unrooted) {
            break;
        }
        if ((s->elide_old[end] != 0u ? 1u : 0u) != first_eo
            || (s->elide_new[end] != 0u ? 1u : 0u) != first_en) {
            break;
        }
        end++;
    }
    return end;
}

/* ---- 3. OP_BOX_FILL ---- */

typedef struct {
    int32_t x0, y0, z0, dx, dy, dz, order_code;
    int64_t step_tick;
} GlBoxMatch;

static int32_t gl_detect_box_fill(const GlLcauSoa* s, int32_t start, int32_t end, GlBoxMatch* out) {
    const int32_t m = end - start;
    if (m < 4) {
        return 0;
    }
    const int64_t step_tick = gl_sub64(s->ticks[start + 1], s->ticks[start]);
    int32_t min_x = s->xs[start] & 15, max_x = min_x;
    int32_t min_y = s->ys[start], max_y = min_y;
    int32_t min_z = s->zs[start] & 15, max_z = min_z;
    for (int32_t i = start + 1; i < end; i++) {
        if (gl_sub64(s->ticks[i], s->ticks[i - 1]) != step_tick
            || s->old_states[i] != s->old_states[start]
            || s->new_states[i] != s->new_states[start]
            || s->amounts[i] != s->amounts[start]
            || s->meta_ids[i] != s->meta_ids[start]) {
            return 0;
        }
        const int32_t lx = s->xs[i] & 15;
        const int32_t lz = s->zs[i] & 15;
        if (lx < min_x) min_x = lx;
        if (lx > max_x) max_x = lx;
        if (s->ys[i] < min_y) min_y = s->ys[i];
        if (s->ys[i] > max_y) max_y = s->ys[i];
        if (lz < min_z) min_z = lz;
        if (lz > max_z) max_z = lz;
    }
    const int32_t dx = max_x - min_x + 1;
    const int64_t dy64 = (int64_t)max_y - (int64_t)min_y + 1;
    const int32_t dz = max_z - min_z + 1;
    if (dy64 <= 0 || dy64 > 512) {
        return 0;
    }
    const int32_t dy = (int32_t)dy64;
    if ((int64_t)dx * (int64_t)dy * (int64_t)dz != (int64_t)m) {
        return 0;
    }
    const int32_t dims[3] = {dx, dy, dz};
    for (int32_t order = 0; order < 6; order++) {
        const int32_t a0 = kAxisOrders[order][0];
        const int32_t a1 = kAxisOrders[order][1];
        const int32_t a2 = kAxisOrders[order][2];
        int32_t ok = 1;
        int32_t idx = start;
        int32_t c[3] = {0, 0, 0};
        for (c[a0] = 0; c[a0] < dims[a0] && ok; c[a0]++) {
            for (c[a1] = 0; c[a1] < dims[a1] && ok; c[a1]++) {
                for (c[a2] = 0; c[a2] < dims[a2]; c[a2]++) {
                    if ((s->xs[idx] & 15) != min_x + c[0]
                        || s->ys[idx] != min_y + c[1]
                        || (s->zs[idx] & 15) != min_z + c[2]) {
                        ok = 0;
                        break;
                    }
                    idx++;
                }
            }
        }
        if (ok) {
            out->x0 = min_x;
            out->y0 = min_y;
            out->z0 = min_z;
            out->dx = dx;
            out->dy = dy;
            out->dz = dz;
            out->order_code = order;
            out->step_tick = step_tick;
            return 1;
        }
    }
    return 0;
}

static int64_t gl_write_box_fill(
    GlBitWriter* bw, const GlBoxMatch* box, const GlLcauSoa* s, int32_t start, int32_t end, int64_t prev_tick
) {
    gl_bw_bits(bw, (uint64_t)(s->actions[start] & 15u), 4);
    if (s->state_linked) {
        gl_bw_bit(bw, s->elide_old[start] ? 1u : 0u);
        gl_bw_bit(bw, s->elide_new[start] ? 1u : 0u);
    }
    gl_bw_bit(bw, s->meta_ids[start] != 0 ? 1u : 0u);
    gl_bw_bit(bw, s->amounts[start] != 0 ? 1u : 0u);
    gl_bw_bit(bw, s->cause_ids[start] != 0 ? 1u : 0u);
    gl_bw_tiered_idx(bw, s->actor_ranks[start], s->actor_size);
    if (s->cause_ids[start] != 0) gl_bw_zz_varlong(bw, s->cause_ids[start]);
    gl_bw_signed_rice(bw, gl_sub64(s->ticks[start], prev_tick), 2);
    gl_bw_signed_rice(bw, box->step_tick, 1);
    gl_bw_bits(bw, (uint64_t)box->x0, 4);
    gl_bw_signed_rice(bw, (int64_t)box->y0 - 64, 5);
    gl_bw_bits(bw, (uint64_t)box->z0, 4);
    gl_bw_bits(bw, (uint64_t)(box->dx - 1), 4);
    gl_bw_unsigned_rice(bw, (uint64_t)(box->dy - 1), 3);
    gl_bw_bits(bw, (uint64_t)(box->dz - 1), 4);
    gl_bw_bits(bw, (uint64_t)box->order_code, 3);
    if (!s->elide_old[start]) gl_bw_tiered_idx(bw, s->old_ranks[start], s->state_size);
    if (!s->elide_new[start]) gl_bw_tiered_idx(bw, s->new_ranks[start], s->state_size);
    if (s->meta_ids[start] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[start], s->meta_size);
    if (s->amounts[start] != 0) gl_bw_signed_rice(bw, (int64_t)s->amounts[start], 2);
    return s->ticks[end - 1];
}

/* ---- 4. OP_RAY_STROKE ---- */

typedef struct {
    int32_t sx, sy, sz, const_dt;
    int64_t step_tick;
} GlRayMatch;

static int32_t gl_detect_ray_stroke(const GlLcauSoa* s, int32_t start, int32_t end, GlRayMatch* out) {
    if (end - start < 4) {
        return 0;
    }
    const int32_t sx = gl_sub32(s->xs[start + 1], s->xs[start]);
    const int32_t sy = gl_sub32(s->ys[start + 1], s->ys[start]);
    const int32_t sz = gl_sub32(s->zs[start + 1], s->zs[start]);
    if ((sx == 0 && sy == 0 && sz == 0)
        || sx < -4 || sx > 4
        || sy < -4 || sy > 4
        || sz < -4 || sz > 4) {
        return 0;
    }
    const int64_t step_tick = gl_sub64(s->ticks[start + 1], s->ticks[start]);
    int32_t const_dt = 1;
    for (int32_t i = start + 1; i < end; i++) {
        if (gl_sub32(s->xs[i], s->xs[i - 1]) != sx
            || gl_sub32(s->ys[i], s->ys[i - 1]) != sy
            || gl_sub32(s->zs[i], s->zs[i - 1]) != sz
            || s->old_states[i] != s->old_states[start]
            || s->new_states[i] != s->new_states[start]
            || s->amounts[i] != s->amounts[start]
            || s->meta_ids[i] != s->meta_ids[start]) {
            return 0;
        }
        if (gl_sub64(s->ticks[i], s->ticks[i - 1]) != step_tick) {
            const_dt = 0;
        }
    }
    out->sx = sx;
    out->sy = sy;
    out->sz = sz;
    out->const_dt = const_dt;
    out->step_tick = step_tick;
    return 1;
}

static int64_t gl_write_ray_stroke(
    GlBitWriter* bw, const GlRayMatch* ray, const GlLcauSoa* s, int32_t start, int32_t end, int64_t prev_tick
) {
    const int32_t m = end - start;
    gl_bw_bits(bw, (uint64_t)(s->actions[start] & 15u), 4);
    if (s->state_linked) {
        gl_bw_bit(bw, s->elide_old[start] ? 1u : 0u);
        gl_bw_bit(bw, s->elide_new[start] ? 1u : 0u);
    }
    gl_bw_bit(bw, s->meta_ids[start] != 0 ? 1u : 0u);
    gl_bw_bit(bw, s->amounts[start] != 0 ? 1u : 0u);
    gl_bw_bit(bw, s->cause_ids[start] != 0 ? 1u : 0u);
    gl_bw_bit(bw, (uint32_t)ray->const_dt);
    gl_bw_varint(bw, (uint32_t)m);
    gl_bw_tiered_idx(bw, s->actor_ranks[start], s->actor_size);
    if (s->cause_ids[start] != 0) gl_bw_zz_varlong(bw, s->cause_ids[start]);
    gl_bw_bits(bw, (uint64_t)(s->xs[start] & 15), 4);
    gl_bw_signed_rice(bw, (int64_t)s->ys[start] - 64, 5);
    gl_bw_bits(bw, (uint64_t)(s->zs[start] & 15), 4);
    gl_bw_signed_rice(bw, (int64_t)ray->sx, 1);
    gl_bw_signed_rice(bw, (int64_t)ray->sy, 1);
    gl_bw_signed_rice(bw, (int64_t)ray->sz, 1);
    if (!s->elide_old[start]) gl_bw_tiered_idx(bw, s->old_ranks[start], s->state_size);
    if (!s->elide_new[start]) gl_bw_tiered_idx(bw, s->new_ranks[start], s->state_size);
    if (s->meta_ids[start] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[start], s->meta_size);
    if (s->amounts[start] != 0) gl_bw_signed_rice(bw, (int64_t)s->amounts[start], 2);
    gl_bw_signed_rice(bw, gl_sub64(s->ticks[start], prev_tick), 2);
    if (ray->const_dt) {
        gl_bw_signed_rice(bw, ray->step_tick, 1);
    } else {
        int64_t pt = s->ticks[start];
        for (int32_t i = start + 1; i < end; i++) {
            const int64_t t = s->ticks[i];
            gl_bw_signed_rice(bw, gl_sub64(t, pt), 1);
            pt = t;
        }
    }
    return s->ticks[end - 1];
}

/* ---- 5. OP_FIXED_POS_BURST ---- */

static int32_t gl_is_fixed_pos_run(const GlLcauSoa* s, int32_t start, int32_t end) {
    for (int32_t i = start + 1; i < end; i++) {
        if (s->xs[i] != s->xs[start] || s->ys[i] != s->ys[start] || s->zs[i] != s->zs[start]) {
            return 0;
        }
    }
    return 1;
}

static int64_t gl_write_fixed_pos_burst(
    GlBitWriter* bw, const GlLcauSoa* s, int32_t start, int32_t end, int64_t prev_tick
) {
    const int32_t m = end - start;
    int32_t const_old = 1, const_new = 1, const_meta = 1, const_amt = 1, const_dt = 1;
    const int64_t step_tick = gl_sub64(s->ticks[start + 1], s->ticks[start]);
    for (int32_t i = start + 1; i < end; i++) {
        if (s->old_states[i] != s->old_states[start]) const_old = 0;
        if (s->new_states[i] != s->new_states[start]) const_new = 0;
        if (s->meta_ids[i] != s->meta_ids[start]) const_meta = 0;
        if (s->amounts[i] != s->amounts[start]) const_amt = 0;
        if (gl_sub64(s->ticks[i], s->ticks[i - 1]) != step_tick) const_dt = 0;
    }

    gl_bw_bits(bw, (uint64_t)(s->actions[start] & 15u), 4);
    if (s->state_linked) {
        gl_bw_bit(bw, s->elide_old[start] ? 1u : 0u);
        gl_bw_bit(bw, s->elide_new[start] ? 1u : 0u);
    }
    gl_bw_bit(bw, (uint32_t)const_old);
    gl_bw_bit(bw, (uint32_t)const_new);
    gl_bw_bit(bw, (uint32_t)const_meta);
    gl_bw_bit(bw, (uint32_t)const_amt);
    gl_bw_bit(bw, (uint32_t)const_dt);
    gl_bw_bit(bw, s->cause_ids[start] != 0 ? 1u : 0u);
    gl_bw_varint(bw, (uint32_t)m);
    gl_bw_tiered_idx(bw, s->actor_ranks[start], s->actor_size);
    if (s->cause_ids[start] != 0) gl_bw_zz_varlong(bw, s->cause_ids[start]);
    gl_bw_bits(bw, (uint64_t)(s->xs[start] & 15), 4);
    gl_bw_signed_rice(bw, (int64_t)s->ys[start] - 64, 5);
    gl_bw_bits(bw, (uint64_t)(s->zs[start] & 15), 4);
    if (!s->elide_old[start] && const_old) gl_bw_tiered_idx(bw, s->old_ranks[start], s->state_size);
    if (!s->elide_new[start] && const_new) gl_bw_tiered_idx(bw, s->new_ranks[start], s->state_size);
    if (const_meta) {
        gl_bw_bit(bw, s->meta_ids[start] != 0 ? 1u : 0u);
        if (s->meta_ids[start] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[start], s->meta_size);
    }
    if (const_amt) gl_bw_signed_rice(bw, (int64_t)s->amounts[start], 2);
    gl_bw_signed_rice(bw, gl_sub64(s->ticks[start], prev_tick), 2);
    if (const_dt) gl_bw_signed_rice(bw, step_tick, 1);

    int64_t pt = s->ticks[start];
    for (int32_t i = start; i < end; i++) {
        if (!const_dt && i > start) {
            gl_bw_signed_rice(bw, gl_sub64(s->ticks[i], pt), 1);
            pt = s->ticks[i];
        }
        if (!s->elide_old[start] && !const_old) gl_bw_tiered_idx(bw, s->old_ranks[i], s->state_size);
        if (!s->elide_new[start] && !const_new) gl_bw_tiered_idx(bw, s->new_ranks[i], s->state_size);
        if (!const_meta) {
            gl_bw_bit(bw, s->meta_ids[i] != 0 ? 1u : 0u);
            if (s->meta_ids[i] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[i], s->meta_size);
        }
        if (!const_amt) gl_bw_signed_rice(bw, (int64_t)s->amounts[i], 2);
    }
    return s->ticks[end - 1];
}

/* ---- 6. OP_BOX_BITMASK ---- */

typedef struct {
    int32_t x0, y0, z0, dx, dy, dz, order_code, vol;
    uint8_t bitmask[128];
} GlBitmaskBoxMatch;

static int32_t gl_detect_box_bitmask(const GlLcauSoa* s, int32_t start, int32_t end, GlBitmaskBoxMatch* out) {
    const int32_t m = end - start;
    if (m < 4) {
        return 0;
    }
    int32_t min_x = s->xs[start] & 15, max_x = min_x;
    int32_t min_y = s->ys[start], max_y = min_y;
    int32_t min_z = s->zs[start] & 15, max_z = min_z;
    for (int32_t i = start + 1; i < end; i++) {
        const int32_t lx = s->xs[i] & 15;
        const int32_t lz = s->zs[i] & 15;
        if (lx < min_x) min_x = lx;
        if (lx > max_x) max_x = lx;
        if (s->ys[i] < min_y) min_y = s->ys[i];
        if (s->ys[i] > max_y) max_y = s->ys[i];
        if (lz < min_z) min_z = lz;
        if (lz > max_z) max_z = lz;
    }
    const int32_t dx = max_x - min_x + 1;
    const int64_t dy64 = (int64_t)max_y - (int64_t)min_y + 1;
    const int32_t dz = max_z - min_z + 1;
    if (dy64 <= 0 || dy64 > 64) {
        return 0;
    }
    const int32_t dy = (int32_t)dy64;
    const int32_t vol = dx * dy * dz;
    if (vol > 1024 || vol > m * 5) {
        return 0;
    }
    const int32_t dims[3] = {dx, dy, dz};
    const int32_t mask_bytes = (vol + 7) >> 3;
    for (int32_t order = 0; order < 6; order++) {
        const int32_t a0 = kAxisOrders[order][0];
        const int32_t a1 = kAxisOrders[order][1];
        const int32_t a2 = kAxisOrders[order][2];
        int32_t prev_linear = -1;
        int32_t ok = 1;
        memset(out->bitmask, 0, (size_t)mask_bytes);
        for (int32_t i = start; i < end; i++) {
            const int32_t c[3] = {(s->xs[i] & 15) - min_x, s->ys[i] - min_y, (s->zs[i] & 15) - min_z};
            const int32_t linear = (c[a0] * dims[a1] + c[a1]) * dims[a2] + c[a2];
            if (linear <= prev_linear) {
                ok = 0;
                break;
            }
            prev_linear = linear;
            out->bitmask[linear >> 3] |= (uint8_t)(1u << (uint32_t)(linear & 7));
        }
        if (ok) {
            out->x0 = min_x;
            out->y0 = min_y;
            out->z0 = min_z;
            out->dx = dx;
            out->dy = dy;
            out->dz = dz;
            out->order_code = order;
            out->vol = vol;
            return 1;
        }
    }
    return 0;
}

static int64_t gl_write_box_bitmask(
    GlBitWriter* bw, const GlBitmaskBoxMatch* bbm, const GlLcauSoa* s, int32_t start, int32_t end, int64_t prev_tick
) {
    int32_t const_old = 1, const_new = 1, const_meta = 1, const_amt = 1, same_tick = 1;
    for (int32_t i = start + 1; i < end; i++) {
        if (s->old_states[i] != s->old_states[start]) const_old = 0;
        if (s->new_states[i] != s->new_states[start]) const_new = 0;
        if (s->meta_ids[i] != s->meta_ids[start]) const_meta = 0;
        if (s->amounts[i] != s->amounts[start]) const_amt = 0;
        if (s->ticks[i] != s->ticks[start]) same_tick = 0;
    }

    gl_bw_bits(bw, (uint64_t)(s->actions[start] & 15u), 4);
    if (s->state_linked) {
        gl_bw_bit(bw, s->elide_old[start] ? 1u : 0u);
        gl_bw_bit(bw, s->elide_new[start] ? 1u : 0u);
    }
    gl_bw_bit(bw, (uint32_t)const_old);
    gl_bw_bit(bw, (uint32_t)const_new);
    gl_bw_bit(bw, (uint32_t)const_meta);
    gl_bw_bit(bw, (uint32_t)const_amt);
    gl_bw_bit(bw, (uint32_t)same_tick);
    gl_bw_bit(bw, s->cause_ids[start] != 0 ? 1u : 0u);
    gl_bw_tiered_idx(bw, s->actor_ranks[start], s->actor_size);
    if (s->cause_ids[start] != 0) gl_bw_zz_varlong(bw, s->cause_ids[start]);
    gl_bw_bits(bw, (uint64_t)bbm->x0, 4);
    gl_bw_signed_rice(bw, (int64_t)bbm->y0 - 64, 5);
    gl_bw_bits(bw, (uint64_t)bbm->z0, 4);
    gl_bw_bits(bw, (uint64_t)(bbm->dx - 1), 4);
    gl_bw_unsigned_rice(bw, (uint64_t)(bbm->dy - 1), 3);
    gl_bw_bits(bw, (uint64_t)(bbm->dz - 1), 4);
    gl_bw_bits(bw, (uint64_t)bbm->order_code, 3);
    for (int32_t bit = 0; bit < bbm->vol; bit++) {
        gl_bw_bit(bw, (uint32_t)((bbm->bitmask[bit >> 3] >> (uint32_t)(bit & 7)) & 1u));
    }
    if (!s->elide_old[start] && const_old) gl_bw_tiered_idx(bw, s->old_ranks[start], s->state_size);
    if (!s->elide_new[start] && const_new) gl_bw_tiered_idx(bw, s->new_ranks[start], s->state_size);
    if (const_meta) {
        gl_bw_bit(bw, s->meta_ids[start] != 0 ? 1u : 0u);
        if (s->meta_ids[start] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[start], s->meta_size);
    }
    if (const_amt) gl_bw_signed_rice(bw, (int64_t)s->amounts[start], 2);
    gl_bw_signed_rice(bw, gl_sub64(s->ticks[start], prev_tick), 2);

    int64_t pt = s->ticks[start];
    for (int32_t i = start; i < end; i++) {
        if (!same_tick && i > start) {
            gl_bw_signed_rice(bw, gl_sub64(s->ticks[i], pt), 1);
            pt = s->ticks[i];
        }
        if (!s->elide_old[start] && !const_old) gl_bw_tiered_idx(bw, s->old_ranks[i], s->state_size);
        if (!s->elide_new[start] && !const_new) gl_bw_tiered_idx(bw, s->new_ranks[i], s->state_size);
        if (!const_meta) {
            gl_bw_bit(bw, s->meta_ids[i] != 0 ? 1u : 0u);
            if (s->meta_ids[i] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[i], s->meta_size);
        }
        if (!const_amt) gl_bw_signed_rice(bw, (int64_t)s->amounts[i], 2);
    }
    return s->ticks[end - 1];
}

/* ---- 7. OP_LIFTED_RUN ---- */

static int64_t gl_write_lifted_run(
    GlBitWriter* bw, const GlLcauSoa* s, int32_t start, int32_t end, int64_t prev_tick
) {
    const int32_t m = end - start;
    int32_t const_old = 1, const_new = 1, const_meta = 1, const_amt = 1, same_tick = 1;
    for (int32_t i = start + 1; i < end; i++) {
        if (s->old_states[i] != s->old_states[start]) const_old = 0;
        if (s->new_states[i] != s->new_states[start]) const_new = 0;
        if (s->meta_ids[i] != s->meta_ids[start]) const_meta = 0;
        if (s->amounts[i] != s->amounts[start]) const_amt = 0;
        if (s->ticks[i] != s->ticks[start]) same_tick = 0;
    }

    gl_bw_bits(bw, (uint64_t)(s->actions[start] & 15u), 4);
    if (s->state_linked) {
        gl_bw_bit(bw, s->elide_old[start] ? 1u : 0u);
        gl_bw_bit(bw, s->elide_new[start] ? 1u : 0u);
    }
    gl_bw_bit(bw, (uint32_t)const_old);
    gl_bw_bit(bw, (uint32_t)const_new);
    gl_bw_bit(bw, (uint32_t)const_meta);
    gl_bw_bit(bw, (uint32_t)const_amt);
    gl_bw_bit(bw, (uint32_t)same_tick);
    gl_bw_bit(bw, s->cause_ids[start] != 0 ? 1u : 0u);
    gl_bw_varint(bw, (uint32_t)m);
    gl_bw_tiered_idx(bw, s->actor_ranks[start], s->actor_size);
    if (s->cause_ids[start] != 0) gl_bw_zz_varlong(bw, s->cause_ids[start]);
    if (!s->elide_old[start] && const_old) gl_bw_tiered_idx(bw, s->old_ranks[start], s->state_size);
    if (!s->elide_new[start] && const_new) gl_bw_tiered_idx(bw, s->new_ranks[start], s->state_size);
    if (const_meta) {
        gl_bw_bit(bw, s->meta_ids[start] != 0 ? 1u : 0u);
        if (s->meta_ids[start] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[start], s->meta_size);
    }
    if (const_amt) gl_bw_signed_rice(bw, (int64_t)s->amounts[start], 2);
    gl_bw_signed_rice(bw, gl_sub64(s->ticks[start], prev_tick), 2);

    int32_t prev_x = s->xs[start] & 15;
    int32_t prev_y = s->ys[start];
    int32_t prev_z = s->zs[start] & 15;
    gl_bw_bits(bw, (uint64_t)prev_x, 4);
    gl_bw_signed_rice(bw, (int64_t)prev_y - 64, 5);
    gl_bw_bits(bw, (uint64_t)prev_z, 4);

    int64_t pt = s->ticks[start];
    for (int32_t i = start; i < end; i++) {
        if (i > start) {
            if (!same_tick) {
                gl_bw_signed_rice(bw, gl_sub64(s->ticks[i], pt), 1);
                pt = s->ticks[i];
            }
            const int32_t lx = s->xs[i] & 15;
            const int32_t lz = s->zs[i] & 15;
            gl_bw_signed_rice(bw, (int64_t)gl_sub32(lx, prev_x), 1);
            gl_bw_signed_rice(bw, (int64_t)gl_sub32(s->ys[i], prev_y), 1);
            gl_bw_signed_rice(bw, (int64_t)gl_sub32(lz, prev_z), 1);
            prev_x = lx;
            prev_y = s->ys[i];
            prev_z = lz;
        }
        if (!s->elide_old[start] && !const_old) gl_bw_tiered_idx(bw, s->old_ranks[i], s->state_size);
        if (!s->elide_new[start] && !const_new) gl_bw_tiered_idx(bw, s->new_ranks[i], s->state_size);
        if (!const_meta) {
            gl_bw_bit(bw, s->meta_ids[i] != 0 ? 1u : 0u);
            if (s->meta_ids[i] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[i], s->meta_size);
        }
        if (!const_amt) gl_bw_signed_rice(bw, (int64_t)s->amounts[i], 2);
    }
    return s->ticks[end - 1];
}

/* ---- 0. OP_ATOMIC ---- */

static int64_t gl_write_atomic(GlBitWriter* bw, const GlLcauSoa* s, int32_t i, int64_t prev_tick) {
    gl_bw_bits(bw, (uint64_t)(s->actions[i] & 15u), 4);
    if (s->state_linked) {
        gl_bw_bit(bw, s->elide_old[i] ? 1u : 0u);
        gl_bw_bit(bw, s->elide_new[i] ? 1u : 0u);
    }
    gl_bw_bit(bw, s->meta_ids[i] != 0 ? 1u : 0u);
    gl_bw_bit(bw, s->amounts[i] != 0 ? 1u : 0u);
    gl_bw_bit(bw, s->cause_ids[i] != 0 ? 1u : 0u);
    gl_bw_signed_rice(bw, gl_sub64(s->ticks[i], prev_tick), 2);
    gl_bw_tiered_idx(bw, s->actor_ranks[i], s->actor_size);
    gl_bw_bits(bw, (uint64_t)(s->xs[i] & 15), 4);
    gl_bw_bits(bw, (uint64_t)(s->zs[i] & 15), 4);
    gl_bw_signed_rice(bw, (int64_t)s->ys[i] - 64, 5);
    if (!s->elide_old[i]) gl_bw_tiered_idx(bw, s->old_ranks[i], s->state_size);
    if (!s->elide_new[i]) gl_bw_tiered_idx(bw, s->new_ranks[i], s->state_size);
    if (s->meta_ids[i] != 0) gl_bw_tiered_idx(bw, s->meta_ranks[i], s->meta_size);
    if (s->amounts[i] != 0) gl_bw_signed_rice(bw, (int64_t)s->amounts[i], 2);
    if (s->cause_ids[i] != 0) gl_bw_zz_varlong(bw, s->cause_ids[i]);
    return s->ticks[i];
}

/* ---- MODE 1: CAUSAL_BITPACK ---- */

static int32_t gl_encode_causal_body(
    const GlLcauSoa* s,
    const int32_t* state_dict,
    const int32_t* meta_dict,
    uint8_t* body_buf,
    int32_t body_cap,
    int32_t* out_lifted
) {
    GlBitWriter bw;
    gl_bw_init(&bw, body_buf, body_cap);
    gl_bw_dict(&bw, state_dict, s->state_size);
    gl_bw_dict(&bw, meta_dict, s->meta_size);
    gl_bw_varint(&bw, (uint32_t)s->n);

    int32_t lifted = 0;
    int64_t prev_tick = s->ticks[0];
    int32_t i = 0;
    while (i < s->n) {
        const int32_t osc_end = gl_detect_piston_osc_end(s, i);
        if (osc_end - i >= 4) {
            gl_bw_bits(&bw, GL_OP_PISTON_OSC, 3);
            prev_tick = gl_write_piston_osc(&bw, s, i, osc_end, prev_tick);
            lifted += (osc_end - i);
            i = osc_end;
            continue;
        }
        GlPeriodicCycleMatch cyc;
        if (gl_detect_periodic_cycle(s, i, &cyc)) {
            gl_bw_bits(&bw, GL_OP_PISTON_OSC, 3);
            prev_tick = gl_write_periodic_cycle(&bw, &cyc, s, i, prev_tick);
            const int32_t cyc_total = cyc.cycle_len * cyc.repeat_count;
            lifted += cyc_total;
            i += cyc_total;
            continue;
        }
        const int32_t mirror_half = gl_detect_water_mirror_half(s, i);
        if (mirror_half >= 3) {
            gl_bw_bits(&bw, GL_OP_WATER_MIRROR, 3);
            prev_tick = gl_write_water_mirror(&bw, s, i, mirror_half, prev_tick);
            lifted += mirror_half * 2;
            i += mirror_half * 2;
            continue;
        }
        const int32_t run_end = gl_find_causal_run_end(s, i);
        const int32_t run_len = run_end - i;
        if (run_len >= 3) {
            GlBoxMatch box;
            if (gl_detect_box_fill(s, i, run_end, &box)) {
                gl_bw_bits(&bw, GL_OP_BOX_FILL, 3);
                prev_tick = gl_write_box_fill(&bw, &box, s, i, run_end, prev_tick);
                lifted += run_len;
                i = run_end;
                continue;
            }
            GlRayMatch ray;
            if (gl_detect_ray_stroke(s, i, run_end, &ray)) {
                gl_bw_bits(&bw, GL_OP_RAY_STROKE, 3);
                prev_tick = gl_write_ray_stroke(&bw, &ray, s, i, run_end, prev_tick);
                lifted += run_len;
                i = run_end;
                continue;
            }
            if (gl_is_fixed_pos_run(s, i, run_end)) {
                gl_bw_bits(&bw, GL_OP_FIXED_POS_BURST, 3);
                prev_tick = gl_write_fixed_pos_burst(&bw, s, i, run_end, prev_tick);
                lifted += run_len;
                i = run_end;
                continue;
            }
            GlBitmaskBoxMatch bbm;
            if (gl_detect_box_bitmask(s, i, run_end, &bbm)) {
                gl_bw_bits(&bw, GL_OP_BOX_BITMASK, 3);
                prev_tick = gl_write_box_bitmask(&bw, &bbm, s, i, run_end, prev_tick);
                lifted += run_len;
                i = run_end;
                continue;
            }
            gl_bw_bits(&bw, GL_OP_LIFTED_RUN, 3);
            prev_tick = gl_write_lifted_run(&bw, s, i, run_end, prev_tick);
            lifted += run_len;
            i = run_end;
        } else {
            gl_bw_bits(&bw, GL_OP_ATOMIC, 3);
            prev_tick = gl_write_atomic(&bw, s, i, prev_tick);
            i++;
        }
    }
    *out_lifted = lifted;
    return gl_bw_finish(&bw);
}

/* ---- MODE 2: COLUMNAR_BITPACK ---- */

static int32_t gl_encode_columnar_body(
    const GlLcauSoa* s,
    int32_t min_y,
    int32_t delta_y,
    const int32_t* state_dict,
    const int32_t* meta_dict,
    uint8_t* body_buf,
    int32_t body_cap
) {
    const int32_t n = s->n;
    GlBitWriter bw;
    gl_bw_init(&bw, body_buf, body_cap);
    gl_bw_dict(&bw, state_dict, s->state_size);
    gl_bw_dict(&bw, meta_dict, s->meta_size);
    gl_bw_varint(&bw, (uint32_t)n);

    int32_t any_meta = 0, any_amt = 0, any_cause = 0, single_action = 1;
    const uint8_t first_action = s->actions[0];
    for (int32_t i = 0; i < n; i++) {
        if (s->meta_ids[i] != 0) any_meta = 1;
        if (s->amounts[i] != 0) any_amt = 1;
        if (s->cause_ids[i] != 0) any_cause = 1;
        if (s->actions[i] != first_action) single_action = 0;
    }

    gl_bw_bit(&bw, (uint32_t)single_action);
    gl_bw_bit(&bw, (uint32_t)any_meta);
    gl_bw_bit(&bw, (uint32_t)any_amt);
    gl_bw_bit(&bw, (uint32_t)any_cause);
    const int32_t y_bits = gl_bits_required(delta_y + 1);

    /* Col 0: actions */
    if (single_action) {
        gl_bw_bits(&bw, (uint64_t)(first_action & 15u), 4);
    } else {
        for (int32_t i = 0; i < n; i++) {
            gl_bw_bits(&bw, (uint64_t)(s->actions[i] & 15u), 4);
        }
    }

    /* Col 1: ticks */
    uint64_t tick_sum = 0ULL;
    int64_t pt = s->ticks[0];
    for (int32_t i = 0; i < n; i++) {
        const int64_t d = gl_sub64(s->ticks[i], pt);
        tick_sum += gl_uabs64(d);
        pt = s->ticks[i];
    }
    const int32_t tick_k = gl_choose_rice_k(tick_sum, n);
    gl_bw_bits(&bw, (uint64_t)tick_k, 3);
    pt = s->ticks[0];
    for (int32_t i = 0; i < n; i++) {
        gl_bw_signed_rice(&bw, gl_sub64(s->ticks[i], pt), tick_k);
        pt = s->ticks[i];
    }

    /* Col 2: coordinates */
    for (int32_t i = 0; i < n; i++) {
        gl_bw_bits(&bw, (uint64_t)(s->xs[i] & 15), 4);
        gl_bw_bits(&bw, (uint64_t)(s->zs[i] & 15), 4);
        if (y_bits > 0) {
            gl_bw_bits(&bw, (uint64_t)(uint32_t)gl_sub32(s->ys[i], min_y), y_bits);
        }
    }

    /* Col 3: actors */
    const int32_t actor_fixed_bits = gl_bits_required(s->actor_size);
    int64_t actor_tiered_bits = 0;
    for (int32_t i = 0; i < n; i++) {
        actor_tiered_bits += gl_tiered_bit_cost(s->actor_ranks[i], s->actor_size, actor_fixed_bits);
    }
    const int32_t actor_use_tiered = actor_tiered_bits < (int64_t)n * (int64_t)actor_fixed_bits;
    gl_bw_bit(&bw, (uint32_t)actor_use_tiered);
    for (int32_t i = 0; i < n; i++) {
        if (actor_use_tiered) {
            gl_bw_tiered_idx(&bw, s->actor_ranks[i], s->actor_size);
        } else if (actor_fixed_bits > 0) {
            gl_bw_bits(&bw, (uint64_t)(uint32_t)s->actor_ranks[i], actor_fixed_bits);
        }
    }

    /* Col 4: compact 2-bit elision mode */
    if (s->state_linked) {
        int32_t voxel_count = 0, miss_old = 0, miss_new = 0;
        for (int32_t i = 0; i < n; i++) {
            if (gl_is_voxel_action(s->actions[i])) {
                voxel_count++;
                if (!s->elide_old[i]) miss_old++;
                if (!s->elide_new[i]) miss_new++;
            }
        }
        const int32_t total_miss = miss_old + miss_new;
        const int32_t idx_bits = gl_bits_required(n);
        const int32_t sparse_bits = 8 + total_miss * (idx_bits + 1);
        const int32_t raw_bits = voxel_count * 2;
        if (total_miss == 0) {
            gl_bw_bits(&bw, 0u, 2);
        } else if (miss_old == 0 && voxel_count <= sparse_bits) {
            gl_bw_bits(&bw, 1u, 2);
            for (int32_t i = 0; i < n; i++) {
                if (gl_is_voxel_action(s->actions[i])) {
                    gl_bw_bit(&bw, s->elide_new[i] ? 1u : 0u);
                }
            }
        } else if (sparse_bits < raw_bits) {
            gl_bw_bits(&bw, 2u, 2);
            gl_bw_varint(&bw, (uint32_t)total_miss);
            for (int32_t i = 0; i < n; i++) {
                if (gl_is_voxel_action(s->actions[i])) {
                    if (!s->elide_old[i]) {
                        if (idx_bits > 0) gl_bw_bits(&bw, (uint64_t)(uint32_t)i, idx_bits);
                        gl_bw_bit(&bw, 0u);
                    }
                    if (!s->elide_new[i]) {
                        if (idx_bits > 0) gl_bw_bits(&bw, (uint64_t)(uint32_t)i, idx_bits);
                        gl_bw_bit(&bw, 1u);
                    }
                }
            }
        } else {
            gl_bw_bits(&bw, 3u, 2);
            for (int32_t i = 0; i < n; i++) {
                if (gl_is_voxel_action(s->actions[i])) {
                    gl_bw_bit(&bw, s->elide_old[i] ? 1u : 0u);
                    gl_bw_bit(&bw, s->elide_new[i] ? 1u : 0u);
                }
            }
        }
    }

    /* Col 5: states */
    const int32_t state_fixed_bits = gl_bits_required(s->state_size);
    int32_t state_count = 0;
    int64_t state_tiered_bits = 0;
    for (int32_t i = 0; i < n; i++) {
        if (!s->elide_old[i]) {
            state_count++;
            state_tiered_bits += gl_tiered_bit_cost(s->old_ranks[i], s->state_size, state_fixed_bits);
        }
        if (!s->elide_new[i]) {
            state_count++;
            state_tiered_bits += gl_tiered_bit_cost(s->new_ranks[i], s->state_size, state_fixed_bits);
        }
    }
    const int32_t state_use_tiered = state_tiered_bits < (int64_t)state_count * (int64_t)state_fixed_bits;
    gl_bw_bit(&bw, (uint32_t)state_use_tiered);
    for (int32_t i = 0; i < n; i++) {
        if (!s->elide_old[i]) {
            if (state_use_tiered) gl_bw_tiered_idx(&bw, s->old_ranks[i], s->state_size);
            else if (state_fixed_bits > 0) gl_bw_bits(&bw, (uint64_t)(uint32_t)s->old_ranks[i], state_fixed_bits);
        }
        if (!s->elide_new[i]) {
            if (state_use_tiered) gl_bw_tiered_idx(&bw, s->new_ranks[i], s->state_size);
            else if (state_fixed_bits > 0) gl_bw_bits(&bw, (uint64_t)(uint32_t)s->new_ranks[i], state_fixed_bits);
        }
    }

    /* Col 6: metaIds */
    if (any_meta) {
        for (int32_t i = 0; i < n; i++) {
            gl_bw_bit(&bw, s->meta_ids[i] != 0 ? 1u : 0u);
            if (s->meta_ids[i] != 0) {
                gl_bw_tiered_idx(&bw, s->meta_ranks[i], s->meta_size);
            }
        }
    }

    /* Col 7: amounts */
    if (any_amt) {
        uint64_t amt_sum = 0ULL;
        for (int32_t i = 0; i < n; i++) {
            amt_sum += gl_uabs64((int64_t)s->amounts[i]);
        }
        const int32_t amt_k = gl_choose_rice_k(amt_sum, n);
        gl_bw_bits(&bw, (uint64_t)amt_k, 3);
        for (int32_t i = 0; i < n; i++) {
            gl_bw_signed_rice(&bw, (int64_t)s->amounts[i], amt_k);
        }
    }

    /* Col 8: rootCauseId RLE */
    if (any_cause) {
        int32_t pos = 0;
        while (pos < n) {
            const int64_t cid = s->cause_ids[pos];
            int32_t run = 1;
            while (pos + run < n && s->cause_ids[pos + run] == cid) {
                run++;
            }
            gl_bw_varint(&bw, (uint32_t)run);
            gl_bw_zz_varlong(&bw, cid);
            pos += run;
        }
    }

    return gl_bw_finish(&bw);
}

/* ---- MODE 0: MICRO_INLINE (n <= 8) ---- */

static int32_t gl_encode_micro_inline_body(const GlLcauSoa* s, uint8_t* body_buf, int32_t body_cap) {
    GlBitWriter bw;
    gl_bw_init(&bw, body_buf, body_cap);
    gl_bw_varint(&bw, (uint32_t)s->n);
    int64_t prev_tick = s->ticks[0];
    for (int32_t i = 0; i < s->n; i++) {
        gl_bw_bits(&bw, (uint64_t)(s->actions[i] & 15u), 4);
        if (s->state_linked) {
            gl_bw_bit(&bw, s->elide_old[i] ? 1u : 0u);
            gl_bw_bit(&bw, s->elide_new[i] ? 1u : 0u);
        }
        gl_bw_bit(&bw, s->meta_ids[i] != 0 ? 1u : 0u);
        gl_bw_bit(&bw, s->amounts[i] != 0 ? 1u : 0u);
        gl_bw_bit(&bw, s->cause_ids[i] != 0 ? 1u : 0u);
        gl_bw_signed_rice(&bw, gl_sub64(s->ticks[i], prev_tick), 2);
        prev_tick = s->ticks[i];
        gl_bw_zz_varint(&bw, s->actors[i]);
        gl_bw_bits(&bw, (uint64_t)(s->xs[i] & 15), 4);
        gl_bw_bits(&bw, (uint64_t)(s->zs[i] & 15), 4);
        gl_bw_zz_varint(&bw, s->ys[i]);
        if (!s->elide_old[i]) gl_bw_zz_varint(&bw, s->old_states[i]);
        if (!s->elide_new[i]) gl_bw_zz_varint(&bw, s->new_states[i]);
        if (s->meta_ids[i] != 0) gl_bw_varint(&bw, (uint32_t)s->meta_ids[i]);
        if (s->amounts[i] != 0) gl_bw_zz_varint(&bw, s->amounts[i]);
        if (s->cause_ids[i] != 0) gl_bw_zz_varlong(&bw, s->cause_ids[i]);
    }
    return gl_bw_finish(&bw);
}

/* =========================================================================
 * Exported Entry Point: gl_lcau_encode_chunk_soa
 * ========================================================================= */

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
    int32_t* out_meta2
) {
    if (out_meta2 == NULL) {
        return GL_ERR_NULL;
    }
    out_meta2[0] = 0;
    out_meta2[1] = 0;
    if (event_count <= 0 || event_count > 4000000) {
        return GL_ERR_INVALID_ARG;
    }
    if (ticks == NULL || xs == NULL || ys == NULL || zs == NULL
        || actors == NULL || actions == NULL || old_states == NULL || new_states == NULL
        || amounts == NULL || meta_ids == NULL || cause_ids == NULL
        || elide_old == NULL || elide_new == NULL
        || scratch_buf == NULL || out_buf == NULL) {
        return GL_ERR_NULL;
    }
    if (out_cap < 32 || scratch_cap < 1024) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }

    const int32_t n = event_count;
    const int32_t actor_ht_cap = gl_next_pow2_i32(n <= (1 << 26) ? (n * 2) : (1 << 27));
    const int32_t state_ht_cap = gl_next_pow2_i32(n <= (1 << 25) ? (n * 4) : (1 << 27));
    const int32_t meta_ht_cap = actor_ht_cap;

    int32_t sc_off = 0;
    int32_t* actor_ht_k = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, actor_ht_cap * 4, 8);
    int32_t* actor_ht_v = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, actor_ht_cap * 4, 8);
    int32_t* state_ht_k = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, state_ht_cap * 4, 8);
    int32_t* state_ht_v = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, state_ht_cap * 4, 8);
    int32_t* meta_ht_k  = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, meta_ht_cap * 4, 8);
    int32_t* meta_ht_v  = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, meta_ht_cap * 4, 8);

    GlKeyFreq* sort_buf = (GlKeyFreq*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, (n * 2) * (int32_t)sizeof(GlKeyFreq), 8);
    int32_t* actor_dict = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, n * 4, 4);
    int32_t* state_dict = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, (n * 2) * 4, 4);
    int32_t* meta_dict  = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, n * 4, 4);

    int32_t* actor_ranks = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, n * 4, 4);
    int32_t* old_ranks   = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, n * 4, 4);
    int32_t* new_ranks   = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, n * 4, 4);
    int32_t* meta_ranks  = (int32_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, n * 4, 4);

    const int32_t micro_hdr_cap = 32 + n * 5;
    uint8_t* micro_hdr_buf = (uint8_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, micro_hdr_cap, 8);
    if (!actor_ht_k || !actor_ht_v || !state_ht_k || !state_ht_v || !meta_ht_k || !meta_ht_v
        || !sort_buf || !actor_dict || !state_dict || !meta_dict
        || !actor_ranks || !old_ranks || !new_ranks || !meta_ranks || !micro_hdr_buf) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }

    sc_off = (sc_off + 7) & ~7;
    const int32_t rem_scratch = (sc_off < scratch_cap) ? (scratch_cap - sc_off) : 0;
    const int32_t body_cap = (rem_scratch / 2) & ~7;
    if (body_cap < 256) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    uint8_t* causal_buf   = (uint8_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, body_cap, 8);
    uint8_t* columnar_buf = (uint8_t*)gl_scratch_alloc(scratch_buf, scratch_cap, &sc_off, body_cap, 8);
    if (!causal_buf || !columnar_buf) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }

    memset(actor_ht_v, 0, (size_t)actor_ht_cap * sizeof(int32_t));
    memset(state_ht_v, 0, (size_t)state_ht_cap * sizeof(int32_t));
    memset(meta_ht_v,  0, (size_t)meta_ht_cap * sizeof(int32_t));

    const uint32_t actor_mask = (uint32_t)(actor_ht_cap - 1);
    const uint32_t state_mask = (uint32_t)(state_ht_cap - 1);
    const uint32_t meta_mask  = (uint32_t)(meta_ht_cap - 1);

    int32_t actor_u = 0, state_u = 0, meta_u = 0;
    int32_t min_lx = xs[0] & 15, max_lx = min_lx;
    int32_t min_lz = zs[0] & 15, max_lz = min_lz;
    int32_t min_y = ys[0], max_y = min_y;

    for (int32_t i = 0; i < n; i++) {
        gl_ht_inc(actor_ht_k, actor_ht_v, actor_mask, actors[i], &actor_u);
        if (meta_ids[i] != 0) {
            gl_ht_inc(meta_ht_k, meta_ht_v, meta_mask, meta_ids[i], &meta_u);
        }
        if (!state_linked || elide_old[i] == 0u) {
            gl_ht_inc(state_ht_k, state_ht_v, state_mask, old_states[i], &state_u);
        }
        if (!state_linked || elide_new[i] == 0u) {
            gl_ht_inc(state_ht_k, state_ht_v, state_mask, new_states[i], &state_u);
        }
        const int32_t lx = xs[i] & 15;
        const int32_t lz = zs[i] & 15;
        const int32_t y = ys[i];
        if (lx < min_lx) min_lx = lx;
        if (lx > max_lx) max_lx = lx;
        if (lz < min_lz) min_lz = lz;
        if (lz > max_lz) max_lz = lz;
        if (y < min_y) min_y = y;
        if (y > max_y) max_y = y;
    }

    const int64_t delta_y64 = (int64_t)max_y - (int64_t)min_y;
    if (delta_y64 < 0 || delta_y64 > 16777216) {
        return GL_ERR_INVALID_ARG;
    }
    const int32_t delta_y = (int32_t)delta_y64;
    const int32_t min_sec_y_local = gl_floor_div16(min_y);
    uint32_t rel_sec_mask = 0u;
    for (int32_t i = 0; i < n; i++) {
        const int32_t sd = gl_floor_div16(ys[i]) - min_sec_y_local;
        rel_sec_mask |= (sd >= 31 ? (1u << 31) : (1u << (uint32_t)sd));
    }

    const int32_t actor_size = gl_finalize_ranked_dict(actor_ht_k, actor_ht_v, actor_ht_cap, sort_buf, actor_dict);
    const int32_t state_size = gl_finalize_ranked_dict(state_ht_k, state_ht_v, state_ht_cap, sort_buf, state_dict);
    const int32_t meta_size  = gl_finalize_ranked_dict(meta_ht_k,  meta_ht_v,  meta_ht_cap,  sort_buf, meta_dict);

    for (int32_t i = 0; i < n; i++) {
        actor_ranks[i] = gl_ht_lookup(actor_ht_k, actor_ht_v, actor_mask, actors[i]);
        old_ranks[i]   = (!state_linked || elide_old[i] == 0u)
            ? gl_ht_lookup(state_ht_k, state_ht_v, state_mask, old_states[i]) : 0;
        new_ranks[i]   = (!state_linked || elide_new[i] == 0u)
            ? gl_ht_lookup(state_ht_k, state_ht_v, state_mask, new_states[i]) : 0;
        meta_ranks[i]  = meta_ids[i] != 0
            ? gl_ht_lookup(meta_ht_k, meta_ht_v, meta_mask, meta_ids[i]) : 0;
    }

    /* Encode uncompressed direct-access micro-header. */
    GlByteWriter mh_w;
    gl_byw_init(&mh_w, micro_hdr_buf, micro_hdr_cap);
    gl_byw_u8(&mh_w, (uint8_t)(((min_lx & 0xF) << 4) | (max_lx & 0xF)));
    gl_byw_u8(&mh_w, (uint8_t)(((min_lz & 0xF) << 4) | (max_lz & 0xF)));
    gl_byw_zz_varint(&mh_w, min_y);
    gl_byw_varint(&mh_w, (uint32_t)delta_y);
    gl_byw_varint(&mh_w, rel_sec_mask);
    gl_byw_varint(&mh_w, (uint32_t)actor_size);
    for (int32_t i = 0; i < actor_size; i++) {
        gl_byw_zz_varint(&mh_w, actor_dict[i]);
    }
    if (mh_w.overflow) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    const int32_t mh_len = mh_w.pos;

    GlLcauSoa soa;
    soa.n = n;
    soa.ticks = ticks;
    soa.xs = xs;
    soa.ys = ys;
    soa.zs = zs;
    soa.actors = actors;
    soa.actions = actions;
    soa.old_states = old_states;
    soa.new_states = new_states;
    soa.amounts = amounts;
    soa.meta_ids = meta_ids;
    soa.cause_ids = cause_ids;
    soa.elide_old = elide_old;
    soa.elide_new = elide_new;
    soa.state_linked = state_linked != 0 ? 1 : 0;
    soa.actor_ranks = actor_ranks;
    soa.old_ranks = old_ranks;
    soa.new_ranks = new_ranks;
    soa.meta_ranks = meta_ranks;
    soa.actor_size = actor_size;
    soa.state_size = state_size;
    soa.meta_size = meta_size;

    int32_t lifted_count = 0;
    const int32_t causal_len = gl_encode_causal_body(&soa, state_dict, meta_dict, causal_buf, body_cap, &lifted_count);
    if (causal_len < 0) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    const int32_t columnar_len = gl_encode_columnar_body(&soa, min_y, delta_y, state_dict, meta_dict, columnar_buf, body_cap);
    if (columnar_len < 0) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }

    int32_t best_mode = GL_LCAU_MODE_CAUSAL;
    const uint8_t* best_body = causal_buf;
    int32_t best_body_len = causal_len;
    int32_t best_total = mh_len + causal_len;

    if (mh_len + columnar_len < best_total) {
        best_mode = GL_LCAU_MODE_COLUMNAR;
        best_body = columnar_buf;
        best_body_len = columnar_len;
        best_total = mh_len + columnar_len;
    }

    uint8_t micro_inline_buf[512];
    if (n <= 8) {
        const int32_t micro_len = gl_encode_micro_inline_body(&soa, micro_inline_buf, (int32_t)sizeof(micro_inline_buf));
        if (micro_len >= 0 && micro_len < best_total) {
            best_mode = GL_LCAU_MODE_MICRO;
            best_body = micro_inline_buf;
            best_body_len = micro_len;
        }
    }

    const uint8_t flags_byte = (uint8_t)(((GL_LCAU_FORMAT_VERSION & 0x0Fu) << 4)
        | ((uint32_t)best_mode & 0x03u)
        | (soa.state_linked ? GL_LCAU_FLAG_STATE_LINK : 0u));

    GlByteWriter frame_w;
    gl_byw_init(&frame_w, out_buf, out_cap);
    gl_byw_le32(&frame_w, GL_LCAU_MAGIC);
    gl_byw_u8(&frame_w, flags_byte);
    gl_byw_zz_varint(&frame_w, chunk_x);
    gl_byw_zz_varint(&frame_w, chunk_z);
    gl_byw_zz_varlong(&frame_w, ticks[0]);
    if (soa.state_linked) {
        const int32_t custom_min_y = (min_sec_y != GL_LCAU_DEFAULT_MIN_SECY);
        const uint64_t packed_start = (((uint64_t)start_root_id) << 1) | (custom_min_y ? 1ULL : 0ULL);
        gl_byw_varlong(&frame_w, packed_start);
        gl_byw_zz_varlong(&frame_w, gl_sub64(end_root_id, start_root_id));
        if (custom_min_y) {
            gl_byw_zz_varint(&frame_w, min_sec_y);
        }
    }
    if (best_mode != GL_LCAU_MODE_MICRO) {
        gl_byw_bytes(&frame_w, micro_hdr_buf, mh_len);
    }
    gl_byw_bytes(&frame_w, best_body, best_body_len);
    if (frame_w.overflow || frame_w.pos > out_cap - 4) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }

    const int32_t isa = goldleaf_native_active_isa();
    const uint32_t crc = gl_crc32c_dispatch(out_buf, frame_w.pos, isa);
    gl_byw_le32(&frame_w, crc);
    if (frame_w.overflow) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }

    out_meta2[0] = frame_w.pos;
    out_meta2[1] = lifted_count;
    return GL_OK;
}
