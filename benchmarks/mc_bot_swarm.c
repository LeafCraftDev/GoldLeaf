/*
 * High-throughput multi-threaded epoll Minecraft 26.3 (777) / 26.4 (778) bot swarm
 * for server capacity bound discovery and portable multi-fork benchmarks.
 *
 * Build:
 *   gcc -O3 -Wall -Wextra -pthread benchmarks/mc_bot_swarm.c -lz -lm -o mc_bot_swarm
 *
 * Stdin commands:
 *   ADD <count> <batch_size> <batch_delay_ms> <wait_timeout_ms>
 *   MODE orbit
 *   MODE walk <radius_blocks> <speed_bps>
 *   MODE stream <speed_bps> [spawn_spread_blocks]
 *   MODE survival <explorer_pct> <churn_pct_per_min> <combat_hz> <flight_bps> [skill_hz]
 *   MODE churn <disconnect_pct_per_min>
 *   MODE actions <toggle_hz>
 *   MODE combat <attack_hz> <target_radius_blocks>
 *   RESET_RTT
 *   STATUS
 *   CLOSE
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>
#include <zlib.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

/* ---- Minimal RFC 1321 MD5 for offline UUIDs ---- */
static const uint32_t MD5_K[64] = {
    0xd76aa478,0xe8c7b756,0x242070db,0xc1bdceee,0xf57c0faf,0x4787c62a,0xa8304613,0xfd469501,
    0x698098d8,0x8b44f7af,0xffff5bb1,0x895cd7be,0x6b901122,0xfd987193,0xa679438e,0x49b40821,
    0xf61e2562,0xc040b340,0x265e5a51,0xe9b6c7aa,0xd62f105d,0x02441453,0xd8a1e681,0xe7d3fbc8,
    0x21e1cde6,0xc33707d6,0xf4d50d87,0x455a14ed,0xa9e3e905,0xfcefa3f8,0x676f02d9,0x8d2a4c8a,
    0xfffa3942,0x8771f681,0x6d9d6122,0xfde5380c,0xa4beea44,0x4bdecfa9,0xf6bb4b60,0xbebfbc70,
    0x289b7ec6,0xeaa127fa,0xd4ef3085,0x04881d05,0xd9d4d039,0xe6db99e5,0x1fa27cf8,0xc4ac5665,
    0xf4292244,0x432aff97,0xab9423a7,0xfc93a039,0x655b59c3,0x8f0ccc92,0xffeff47d,0x85845dd1,
    0x6fa87e4f,0xfe2ce6e0,0xa3014314,0x4e0811a1,0xf7537e82,0xbd3af235,0x2ad7d2bb,0xeb86d391
};
static const uint32_t MD5_S[64] = {
    7,12,17,22,7,12,17,22,7,12,17,22,7,12,17,22,
    5, 9,14,20,5, 9,14,20,5, 9,14,20,5, 9,14,20,
    4,11,16,23,4,11,16,23,4,11,16,23,4,11,16,23,
    6,10,15,21,6,10,15,21,6,10,15,21,6,10,15,21
};

static inline uint32_t rotl32(uint32_t x, uint32_t n) { return (x << n) | (x >> (32 - n)); }

static void md5_hash(const uint8_t *msg, size_t len, uint8_t out[16]) {
    uint8_t buf[128];
    memset(buf, 0, sizeof(buf));
    memcpy(buf, msg, len);
    buf[len] = 0x80;
    size_t blocks = (len + 9 <= 64) ? 1 : 2;
    uint64_t bitlen = (uint64_t)len * 8ULL;
    memcpy(buf + blocks * 64 - 8, &bitlen, 8);

    uint32_t a0 = 0x67452301, b0 = 0xefcdab89, c0 = 0x98badcfe, d0 = 0x10325476;
    for (size_t blk = 0; blk < blocks; blk++) {
        uint32_t M[16];
        memcpy(M, buf + blk * 64, 64);
        uint32_t A = a0, B = b0, C = c0, D = d0;
        for (uint32_t i = 0; i < 64; i++) {
            uint32_t F, g;
            if (i < 16) { F = (B & C) | ((~B) & D); g = i; }
            else if (i < 32) { F = (D & B) | ((~D) & C); g = (5 * i + 1) & 15; }
            else if (i < 48) { F = B ^ C ^ D; g = (3 * i + 5) & 15; }
            else { F = C ^ (B | (~D)); g = (7 * i) & 15; }
            F += A + MD5_K[i] + M[g];
            A = D; D = C; C = B; B += rotl32(F, MD5_S[i]);
        }
        a0 += A; b0 += B; c0 += C; d0 += D;
    }
    memcpy(out, &a0, 4); memcpy(out + 4, &b0, 4); memcpy(out + 8, &c0, 4); memcpy(out + 12, &d0, 4);
}

static void offline_uuid(const char *name, uint8_t out[16]) {
    char tmp[96];
    int n = snprintf(tmp, sizeof(tmp), "OfflinePlayer:%s", name);
    md5_hash((const uint8_t *)tmp, (size_t)n, out);
    out[6] = (uint8_t)((out[6] & 0x0F) | 0x30);
    out[8] = (uint8_t)((out[8] & 0x3F) | 0x80);
}

/* ---- Big-endian & VarInt helpers ---- */
static inline int encode_varint(int32_t val, uint8_t *dst) {
    uint32_t u = (uint32_t)val;
    int n = 0;
    do {
        uint8_t b = (uint8_t)(u & 0x7F);
        u >>= 7;
        if (u) b |= 0x80;
        dst[n++] = b;
    } while (u);
    return n;
}

/* Returns bytes consumed (>0), 0 if incomplete, -1 if malformed */
static inline int decode_varint(const uint8_t *src, size_t avail, int32_t *out) {
    uint32_t val = 0;
    int shift = 0;
    for (int i = 0; i < 5; i++) {
        if ((size_t)i >= avail) return 0;
        uint8_t b = src[i];
        val |= (uint32_t)(b & 0x7F) << shift;
        if (!(b & 0x80)) {
            *out = (int32_t)val;
            return i + 1;
        }
        shift += 7;
    }
    return -1;
}

static inline void put_be16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v >> 8); p[1] = (uint8_t)v;
}
static inline void put_be32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);  p[3] = (uint8_t)v;
}
static inline void put_be64(uint8_t *p, uint64_t v) {
    for (int i = 7; i >= 0; i--) { p[i] = (uint8_t)(v & 0xFF); v >>= 8; }
}
static inline void put_be_f32(uint8_t *p, float f) {
    uint32_t u; memcpy(&u, &f, 4); put_be32(p, u);
}
static inline void put_be_f64(uint8_t *p, double d) {
    uint64_t u; memcpy(&u, &d, 8); put_be64(p, u);
}
static inline uint32_t get_be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}
static inline uint64_t get_be64(const uint8_t *p) {
    uint64_t v = 0;
    for (int i = 0; i < 8; i++) v = (v << 8) | p[i];
    return v;
}
static inline float get_be_f32(const uint8_t *p) {
    uint32_t u = get_be32(p); float f; memcpy(&f, &u, 4); return f;
}
static inline double get_be_f64(const uint8_t *p) {
    uint64_t u = get_be64(p); double d; memcpy(&d, &u, 8); return d;
}

static inline uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000ULL);
}

static inline uint64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)(ts.tv_nsec / 1000ULL);
}

/* ---- Lock-free wire RTT histogram (0..5000ms in 256 buckets) ---- */
#define RTT_HIST_BUCKETS 256
#define MAX_NEARBY_EIDS 16

static inline int rtt_us_to_bucket(uint64_t rtt_us) {
    if (rtt_us < 64000ULL) {
        return (int)(rtt_us / 500ULL);
    } else if (rtt_us < 256000ULL) {
        int b = 128 + (int)((rtt_us - 64000ULL) / 3000ULL);
        return b < 192 ? b : 191;
    } else if (rtt_us < 1000000ULL) {
        int b = 192 + (int)((rtt_us - 256000ULL) / 16000ULL);
        return b < 239 ? b : 238;
    } else {
        int b = 239 + (int)((rtt_us - 1000000ULL) / 250000ULL);
        return b < RTT_HIST_BUCKETS ? b : (RTT_HIST_BUCKETS - 1);
    }
}

static inline double rtt_bucket_upper_ms(int b) {
    if (b < 128) return (double)(b + 1) * 0.5;
    if (b < 192) return 64.0 + (double)(b - 128 + 1) * 3.0;
    if (b < 239) return 256.0 + (double)(b - 192 + 1) * 16.0;
    return 1000.0 + (double)(b - 239 + 1) * 250.0;
}

static double rtt_hist_percentile_ms(const uint64_t hist[RTT_HIST_BUCKETS], uint64_t total, double pct) {
    if (total == 0) return 0.0;
    uint64_t target = (uint64_t)ceil((double)total * pct);
    if (target == 0) target = 1;
    uint64_t acc = 0;
    for (int i = 0; i < RTT_HIST_BUCKETS; i++) {
        acc += hist[i];
        if (acc >= target) return rtt_bucket_upper_ms(i);
    }
    return rtt_bucket_upper_ms(RTT_HIST_BUCKETS - 1);
}

/* ---- Protocol definitions ---- */
typedef struct {
    int cb_add_entity;
    int cb_chunk_batch_finished;
    int cb_disconnect;
    int cb_keep_alive;
    int cb_level_chunk;
    int cb_ping;
    int cb_pong_response;
    int cb_combat_kill;
    int cb_player_pos;
    int cb_set_health;
} ProtoIds;

static ProtoIds get_proto_ids(int protocol) {
    if (protocol >= 778) {
        return (ProtoIds){ 0x01, 0x0C, 0x21, 0x2E, 0x2F, 0x3F, 0x40, 0x46, 0x4A, 0x6B };
    }
    return (ProtoIds){ 0x01, 0x0B, 0x20, 0x2D, 0x2E, 0x3E, 0x3F, 0x45, 0x49, 0x6A };
}

/* ---- Prebaked LeafFuzz PersonaPolicyBotActor Int8[16x16] survival genomes ---- */
static const int EXP2_FRAC_LUT[16] = {
    1024, 1070, 1117, 1166, 1218, 1272, 1328, 1387,
    1448, 1512, 1579, 1649, 1722, 1798, 1878, 1961
};

static const int8_t PERSONA_WEIGHTS[8][256] = {
    /* 0: explorer */ {
         -10,  -3,  -6,  -5,  -4,   3, -14,  -4,  -4,  15, -11,  -1,  -3,   4,   2,  -2,
          22,  -3,   6,  -6, -20,  -1,  -5,   6,  -1, -25,   3,  -2,   1,   1,   0,   2,
          -3,   3, -11,  -9,   1,  -2,  -2,  -1,   0,  -6,  -2,   6,  -6,  25, -20, -15,
          34,   2,  12,   6,  -9,   0,  -7,   6,   5,  -2,  -1,  -1,   1,  -8,  -7,   3,
          -6,   2, -12,   4,   0, -15,  -7,  -2,  -5,   0, -11,  42,   1,  -6, -12,   5,
         -11,  -9,  -6,  -4,   1,  -1,  -9,  11,  -1,   5,  -7,  -4,  -1,  -3,  -4,   1,
          -5,  -2,  -5,  11,  -4,   5,  -2,   7,  -4,  10,   2,  -4, -12,   1,  -6,   1,
         -14,   1,  -6,  -2,  -9,  -2, -12,  39, -10,   8,  46,  -2,   2,  -2,   4,  -9,
           0,   1,  -1,  -8,   3,  -8, -14,  -5,  -6,  -1,  -2,   2,  -8,  -7, -11,   3,
          -7,   8,  -8,   9,   1, -15,  10,   1,  -4, -12, -11,  -3,  -4,  -8,  -4,  -5,
         -13,  -1,  -1,  -3,   2,  -6,   4,   0, -12,   1,  -2,  -1,   7,  -3,  -7,  -6,
         -11,  -3,   0,   0,  34, -14,   3,  -4,  34,  -4,   1,  -1,   9, -14, -15,  11,
           9,   6,   2, -12, -15,   4, -12,   3,  -1,   3,   0, -13,   8,  -5,  -7,   2,
         -11, -17,   1, -10,  -8,   4,  -6, -13,  -2, -10,  -1,   6,  -5,  -9,   1,  -8,
           5,   0,  -1,   0,  -3,  -8,   4,  -4, -18,   2, -13,  -1,   0,  49, -10,  -3,
          -3,  -4, -17,  -4, -12, -11, -11,   1,   4,  -7, -11,  -3,   1,  44,  -3,  -6,
    },
    /* 1: house */ {
         -22,  -1,  -6, -12,  -6, -16,  -9,  -4,  -1,  -3,  -7,   8,   5,  -3,  -6,  -5,
           6,  -7,  -1,   1,  -8,   1, -21,  -1, -12,  -3,   5,  -1,   3,  -1,  -4,   0,
          -4,  -4,  -9,  -2,   3,  -1,  -7,   5,   6,   4,  -6,   1,   7,  36,   3,  -4,
          -5,   2,   6,  10, -16,  -4, -12,  -5,  -2,  14,   1,  -2,   5,   1, -13,   2,
          21,   1,  -7,  -9,  -9, -12,  -4,  -6,   8,   1,   1,  53, -14,  -4,  -9,  -9,
         -20,  -2, -11,  -2,  -8,   6,   7,  -6,  -4,   6,  -3,   1,  -5, -16,   2,  -6,
          -4,  -3,   0,  15,   2,   7,  -7, -12,   6,  10,   5,   0,  -7,   1,  -4,   5,
         -11,   4, -14,  -4,   6,   5,   1,  37, -12,  -9,   2,  -6,  -1,  -4, -12,   3,
          11,  -1, -10, -15,  -5,   8,  45,   3,  -6,   3,   7,  -7,  -7,  -8,   2,  -7,
          -2,  49,  -6,  -1,  -1,  -6,  45, -10,  -8,  -9, -16,  -3,  -3,  -3,  -5,  -5,
          -9,   4, -14,  -4,  -4,  -9,  -2,  -4,   1,   1, -13,  13,   4,  -5,   0,  -7,
           2,   7,  -2,  -3,  35,  -5,   7,  -6,  30,  -1,  -3, -10,   9,  -5,   8,  -1,
           6,   5,  -2,   2,   8,   5, -10,  -7, -11,  62,   3,  -3,  -2, -18,  -5,  -4,
         -16,  -5,   0,   2,  -9,  11,   5, -12,   9,   2, -16,  -8,   3,   4,  11,   2,
           4,   0,   0,  -4,  -1, -10,   1,  -8,  -4,  -1, -10,  -5,  11,  -9, -17,   9,
         -12,   1,   5,  12,   4,  -9,   0,  -7,   1,   0, -10,  -7,  -4,  -1,  -9,  -8,
    },
    /* 2: mineshaft */ {
           5,   3, -15,   3, -18,  -8,  -6, -11,   0,  -6,  -2,  -8,  -3,  -1,  -9,  -5,
          15, -11,  -2,   3,   5,  -5,  -2,   7, -12,  -1, -18, -10,   6,  -8,   8,  -5,
          -7,   0, -12,  -7,   6,  -1,  -4,   1,  -7,  -3,  43,  -5,  -2,  45, -10,   7,
          -2,  -7,  -4,  -1,   1,  -2,  -5,  -4,   1,   7,   0,  -8,   0,   7,  -4,  -1,
          -9,   5,   0, -12,  -4,  37,   1,   2,   1,   2,  -7,  35, -11,  -2,  -3,  -6,
          31,  -1, -17,  10,  -7,   7,  -7,  -5, -13,   9,   2,  -3, -17,   0, -14,  -7,
         -11,  -6,   3,   6,   7,  34,  -1,  -2, -10,   6,  -8,  -8,   2,   1,  -5,  -5,
          -4,  -9,  -6, -19,  -7,   1,   1,  37,   2,  -6,  34,  -8,  -6,   5,  -7,   2,
          -8,  -1, -11, -14,  -4,   2,  -5,   7,  -3,   3,  -6,   9,   4,  -2,   8,   7,
          -2,   5,   6,  10,   4,  -4,  -8, -12,   7,  -5, -10,   4,   1,  -1,  -6,   8,
          -5,  -4, -11, -11,   0,  -8,   1,  -7,  -1, -12,  -7,   3, -11,  -2, -11,  -4,
           3,  -2,  -3,   5,  34,  11,  -3, -14,  26,  -7,  -6,  -8,  -8,  -9,  -6,   3,
          -9, -13,  -9,  -9,  -7, -12,  -5, -10,   3,   4,   6,   3, -10,  -3,   6,  -1,
          -7,   7,   1, -10,  -6,  -3,  -2,  -5,   1,   3, -17,  -2,   0,  -2,  13,  -6,
          -7,  -3, -10,   6,  -5, -17, -22,   4,  13, -10,  -8,  -3,   5,  -4,  -4,   8,
           4,   2,   4, -15,   5,  -5,   3, -11,   2, -13,  -3,  -6,  -7,   5,   1,  -5,
    },
    /* 3: shop */ {
           8,   3, -16,  -1,  -3,  -7, -11,   9,   1,  -2,  -8,   7,   3,  -1,  -1,  -3,
           6,  -4,  -4,   5,   8,  -3,   0,   3,   1,  -7,   7,   2,  -3,  -1,  -1,  -4,
           1,  -3,   0, -16,  -6,  -8,  -3,   3,   5,  -5, -10,   3,  -6,  27, -13,  -8,
         -11,  -7,   3,  13,  -8,   8, -14,  -1,   3,   2,  -2,  -2,   0,  -1, -11,  -1,
           2,  -2,  -9,  -1,   4,  -4,   1,  -5,  20,   8,  -8,  50,   2,  -2, -10, -30,
          -1, -13,  -3,  -1,   4,   1, -12,  -2,  -3,   7,   6,   4,  -9,  -5,  -5,  -5,
         -11, -13,  13,   2,  -2,  -6, -11,  -6,  11,  11,   8,  -8,  -4,  11,  -1,  -2,
           1,  -6,  -3,  -5,   2, -10, -11,  44,  -6,   2,  -9,  -3,   0,  -4,  -6,  -3,
           0,   0,  -7,   3,  -3,  -7,   1,   0,  -5,  -3, -12,   4,  -4,   1,  -5,   2,
          -9,   2,  -5,  -1,  -6, -11,   2,   2,  -1, -11, -10,  -3,   2, -10,   0,  -5,
          -9,  -5,   7, -11,   8,  -7,  -1,  -3,  -5,  -5,  -5,  12,  -1,  -4,  -9,   0,
           3, -12,  -4,   2,  48,  -7,  -2,   1,  36,  -1,   5, -10,   4,   1,   1,  15,
          17,   2,  -4,  -3, -16, -10, -12,   6,  -4,  52,   9,   6,  -4,  -3,  -8,   0,
          -2, -15,   8, -12,   1,  -2,  -7,  -2,   4,   5, -15,  -1,  -6,  -2,   6,  -8,
          12,   7,   2,   3,  -3,  -7, -13,  -4, -22,  -1,  -9,  -2,  10,   0, -10,  46,
          -1,   0,   3,   6,   1,   1,   5,   5,   5,  -8,  -1,   0,  42,   0, -13,   7,
    },
    /* 4: villager */ {
          -6,  -1,  -2,  -1,  -6,  -6, -12,  -7, -15,  13,   2,  -8, -24,  -4,   5,   0,
           1, -10,   5,   2, -18,   3,  -7,   6,   3,  -5,  -6,   5, -12,   0,  -1,   2,
         -11,  -7,  -4,  -5,  -7,  -1,  -6,  -1,  -5,  11, -11,   0,  -6,  32, -18, -16,
          -3,   2,   8,   5,   2,  -3,  -9,  10,  12,  -3,  -7,   3,   0, -15,   1,  -8,
           0,  -2,  -3,  13,  -3,   2,  -5,   8,   6,   0, -11,  45,  11,   1, -13,  -1,
           5,  -9,   5,  -4,   0,  -3, -20,   8,   0,  10, -11,  -7,   0,  -4,  -9,  11,
           5,  -6,   9,   8,   3,   0,  -1,  -4,   0,   0,   3,  -3, -10,   8, -15,   2,
         -16,  -9,  -2,  -3,   0,  -6, -11,  54, -12,  -1,  13,  -6,  -8,  -5,   2,   4,
          -2,  -8,   7,   7,  -2,  -8,   0,  -1,   0, -16,  -1,   4,  -3,  -1,  -8, -12,
          -7, -11,  -8,  10,  -4,  -6,   7,   3,  -7,  -4, -14,  -8,  -3, -14,   4, -14,
         -20, -11,  -1,   0,  -8,  -8,  -7,   7,   0,  -7,   1, -13,   5,  -5,  -1,  -1,
         -11,  -9,   0,  -1,  35, -10,  -7,   4,  31,  -3,  -2,  -1,   2,  -9,  -6,  11,
          -1,  -1,   1, -11,  -5,   0,   3,   7,  -5,  45, -15,  -3,  13,   3, -16,   5,
          -7, -11,  -3, -12,  -8,   6,  -1,  -7,   9,  -5,  -1,   5,  -8,  -4,  -1,  -8,
           4,   0, -11,  -8, -10, -20,  -1,  -3, -20, -11,  -8, -11,  47, -13,   2,  -2,
           1,   0, -18,  -3,  -9,  -7, -13,  -7,   4,  -1,   1,   7,  51,   6,  -5,   2,
    },
    /* 5: caving */ {
         -11,   2,  -5,   5, -19,  -6,  -8, -11, -13,   0, -10, -10,  -6,   5,  -5, -14,
           6, -19,  -6,   6, -12,  -1, -16,   1, -12,   9, -12,  -1,  -1, -10,  11,   3,
          -4,   2,  -9,   4,   6,   2,  -1,   0,   0,   4,  -1, -21,   2,  39,  -8,   7,
         -11,  -8,  -3,   1,  13,   6,  -1,   2,  -5,   5,  -4, -19,  -2,  -2,  -1,  -5,
          -2, -10,  -2, -11,  -5,  43,  -8,   9,   8,   1,  -7,  35, -14,  -2, -18, -15,
          14, -11,  -3,   0,   1,  -3,  -9,   4, -11,   0, -12,  -8,  -4, -17,  -3,   6,
          39,  -1,  -2,   0, -13,  41,  -7,   7,  -2,  -1,  -2,   8,  -6,   5, -18, -13,
         -10, -22,  -5, -11,  12,  -2,   6,  39, -12,  -3,  49,  -2,  -5,   4, -11,   2,
           4,  -9,  17,  -6, -12,   4,   5,  -2, -15, -12,  -6,  -3,   0,   4,  -1,   8,
          -1,  -3,   5,  -8,   9,   4,  -5,  -3,  -2,   6, -12,   1,  -4,   3,   0,   3,
          -4,  -5,  -8,  -3,  -8, -14,  20,   5,  -4,   1,   1, -16, -12,  -6, -11,  -8,
          -3, -15,   0,   1,  26,  -4,  -1,   5,  30,  -5, -12,   1,  -2,  -9,  -6,  -3,
          -6, -24,  -1, -16,   4, -12,   6,  -3,   2,   1,  -2, -15,  -6,   5,  -3,  -5,
         -15,  -5,  -5,  -5, -15,   3,  -5, -13,   3,  -1,  -4,  -2,  -4, -11,   2,  -4,
          -6,  -2,   2,  -3, -13, -10, -10,   0,  -3, -18,  -7,   2,  -5, -16,   2,  -1,
          -3,  -1,  -4, -14,  -7,  -7,  -4,   2, -12,  -5,   4,  -4, -15,   7,  -8,  -9,
    },
    /* 6: machine */ {
           0,  -7,  -8,  -3,   0,  -8, -10,  -5,  -4,  -1,  -5,  -2,   4,   6,   3,  -4,
           9,  -7,   1,  -4, -10,  -4,  -7,   4,   8,   6,   5,   6,   3,   2,  -1,  -7,
           0,   0,  -4, -13,   6,   1,   5,   7,   9,  -4,  -6,  -3,  -7,  40,   3,   7,
          -8,  -4,   6,   7, -13,   5,   3,   2,  -1,   1, -12, -14,  -2,   5, -18,   2,
          38,  -1, -20, -17,   1,   2,   1,  -1,   6,  -4,  -4,  43,  -2, -21,  -4,   5,
         -16,   7, -11,   1,   0,   1,   1,   5,   6, -21,  -1,   4,   8, -14,  -1,  20,
         -12,   1,  -4,  -2,  -8,  -5, -11,  -8,  -4,  16,  10,   5, -14,   2,  -1,  -1,
         -10,  -3,  -6,   8,  -4,   2,  -3,  27, -11,  -3,   5,  -2,   6,  -3,  -5,  -2,
           9,   5,   2,   1,  -2, -11,  10,   6,  -1,   2,  -4,  -7,  -1,   1,  -4,   0,
           5,  13,   5,  -8,  -3,  -3,  -9, -11,  -6,   9,  -5,   6,  -6,  -7,  -2,   5,
          -1,   8,  -4,  -1, -12,  -6,  -8,  -4,   0,  -6,  -5,   1, -16,  -2,   9,  -3,
          -9,  -4,   5, -13,  35, -17,   9,   2,  30, -10,  -5, -10,  -3,   2,  -2, -13,
         -12,   7, -11,   3,   1,  -5,   5,  -6,  -6,   8,  -1,  -4, -13,  -8,  -2,  -9,
          43, -14,   4,  16,   3,   4, -10,  -6,   4,   4,   0,  -6,  -3,   1,  13,  -5,
           3,  -1,   1,   8,  -1,  -9,  -1,  -4,   4,  -9,   3,   1,  41,   2,   7,   2,
           6,  -6,  11, -13,   4,   4,  -3,  -9,  -3,   5, -11,   4,  -6,   9, -10,  -8,
    },
    /* 7: diamond */ {
         -12,   1, -11,  -3,  -4,  -9, -11,  -6,   0,  -5,  -1,  -4, -10, -12,   1,  -3,
          -1,  -8,  -3, -11,  -7,  -1,   1,  10,  -8,  -3,   4, -13,  -8,   6,  -2,   3,
          -1, -10,   1,  -3,  -8,  -9,   6, -13,  -9,  -5,  -8, -17, -14,  40,   4,  -5,
          14,   1, -11, -10,  -2,  -8,  -3,   1, -15,   1,  -3, -15,   0,  -4,  -1,  52,
           4, -14,  -5, -10, -12,  -7,  -2,  -8,   6,   3,  -5,  50,   4,   4,   2,   5,
           3, -15,  -8,   0,   8,  -2, -14,   1,   1,  -9,  -7,   4, -10,   6,  -2, -64,
          -3,  -5,  -2, -15,  -5,  49,  -7,  -2,  -8,  -7,  -6,  -4,  -7,  -6, -17, -85,
          -9,   0,  -7,  -4, -12,  -5,   3,  44,   1,   4,  62,  -3,  -4,  -4,   1,  -5,
         -13, -11,  -4, -18,   4,  -1,  -6,   4,  -4,  -6,  -5,   1,  -5,   7,   2, -10,
          -5, -11,  -5,   4, -13,  -5,  -1,  -4,  -6,   0,  -6,  11,   0,   7,  -6,  14,
           2, -14,  -9, -12,   7,   7,   2,  -3,  -4,  -8,   3,  -8,   1,  11,  -2, -10,
          -3,   1,   1, -14,  39,  -4,  -7,   5,  37, -11, -10,   2,  -4, -13, -15,  -3,
          -2,  -3,  -3, -14,  -2,  -7,   5,   3, -15,  39,   6,  -4,  -4,  -3,  -2, -20,
           0, -13, -11,  -5,  -5, -21,   2,  -2,   8,  -1,  -4,  -1,   1, -23,   1,   1,
          -2,  -1,  -5,  -5,   1,  -4, -11,  -4, -11,   3,  -9,  -8,   5,  -1,  -1,  58,
          -2,  -4,  -6, -14,  -6,  -6, -11,  -9,   7,  -4,   2, -12,  38,  -2,  -4,  64,
    },
};

static inline int8_t clamp_i8(int v) {
    if (v < -127) return -127;
    if (v > 127) return 127;
    return (int8_t)v;
}

static inline int8_t sat_ratio_i8(int count, int cap) {
    int c = count > 0 ? count : 0;
    int m = cap > 0 ? cap : 1;
    if (c >= m) return 127;
    int num = (c * 254) - (((c * c) / m) * 127);
    return clamp_i8(num / m);
}

static inline uint64_t pack_block_pos(int32_t x, int32_t y, int32_t z) {
    return (((uint64_t)((uint32_t)x & 0x3FFFFFFU)) << 38) |
           (((uint64_t)((uint32_t)z & 0x3FFFFFFU)) << 12) |
           ((uint64_t)((uint32_t)y & 0xFFFU));
}

/* Bit-exact port of PersonaPolicyBotActor#selectPolicyActionInt (Q10 fixed-point base-2 LUT softmax) */
static int persona_select_action(const int8_t w[256], const int8_t ctx[16], int temp_shift, uint32_t u_rand) {
    int logits[16];
    int shift = temp_shift > 0 ? temp_shift : 10;
    if (shift < 4) shift = 4;
    if (shift > 16) shift = 16;
    int max_logit = -1073741824;

    for (int a = 0; a < 16; a++) {
        int acc = 0;
        int row = a << 4;
        for (int f = 0; f < 16; f++) {
            acc += (int)w[row + f] * (int)ctx[f];
        }
        logits[a] = acc;
        if (acc > max_logit) max_logit = acc;
    }

    int weights[16];
    uint64_t total = 0;
    for (int a = 0; a < 16; a++) {
        int diff = (logits[a] - max_logit) >> (shift - 4);
        int wt;
        if (diff <= -240) {
            wt = 1;
        } else {
            int neg_diff = (-diff > 0) ? -diff : 0;
            int oct = neg_diff >> 4;
            int rem = neg_diff & 15;
            int base = EXP2_FRAC_LUT[15 - rem];
            int shifted = (oct >= 31) ? 0 : (base >> oct);
            wt = (shifted > 1) ? shifted : 1;
        }
        weights[a] = wt;
        total += (uint64_t)wt;
    }

    uint64_t r = (uint64_t)u_rand % (total > 0 ? total : 1ULL);
    for (int a = 0; a < 16; a++) {
        if (r < (uint64_t)weights[a]) return a;
        r -= (uint64_t)weights[a];
    }
    return 15;
}

enum BotState {
    ST_CONNECTING = 0,
    ST_LOGIN = 1,
    ST_CONFIG = 2,
    ST_PLAY = 3,
    ST_CLOSED = 4,
    ST_RECONNECT_WAIT = 5
};

enum MoveMode {
    MOVE_ORBIT = 0,
    MOVE_WALK = 1,
    MOVE_STREAM = 2,
    MOVE_SURVIVAL = 3,
    MOVE_VANILLA_WALK = 4
};

static inline uint64_t rng_next(uint64_t *s) {
    uint64_t x = *s;
    x ^= x >> 12;
    x ^= x << 25;
    x ^= x >> 27;
    *s = x;
    return x * 2685821657736338717ULL;
}

typedef struct Bot {
    int idx;
    int fd;
    int epoll_mask;
    int state;
    int spawned;
    int comp_thresh;
    int pending_thresh;
    char name[24];

    double x, y, z;
    double origin_x, origin_y, origin_z;
    float yaw, pitch;
    double angle0, angle;
    double vx, vz;
    double phys_vx, phys_vz;
    float last_sent_yaw, last_sent_pitch;
    uint8_t sent_input_flags;
    uint64_t rng;
    uint32_t tick_cnt;
    uint32_t next_turn_tick;
    uint32_t action_acc;
    uint8_t action_phase;
    uint8_t sneaking;
    uint8_t hotbar_slot;
    uint64_t reconnect_at_ms;
    uint32_t combat_acc;
    uint8_t bow_draw_ticks;
    int32_t action_seq;
    int32_t nearby_eids[MAX_NEARBY_EIDS];
    uint8_t nearby_eid_count;
    uint8_t nearby_eid_cursor;

    /* PersonaPolicyBotActor survival state */
    uint8_t persona_id;
    uint8_t sprinting;
    uint8_t container_open;
    uint8_t yaw_idx;
    uint32_t skill_acc;
    uint32_t skill_step;
    int16_t logs_cnt, planks_cnt, cobble_cnt, torches_cnt, util_cnt, ores_cnt, stalled_steps;

    uint8_t *rx_buf;
    size_t rx_cap, rx_len, rx_off;

    uint8_t *tx_buf;
    size_t tx_cap, tx_len, tx_off;
} Bot;

typedef struct Worker {
    int id;
    int epfd;
    int pipe_r, pipe_w;
    pthread_t thread;

    Bot **bots;
    size_t bot_count, bot_cap;

    pthread_mutex_t q_mu;
    int *pending_ids;
    size_t pending_count, pending_cap;

    uint8_t *inflate_buf;
    size_t inflate_cap;
    z_stream peek_zs;
    int peek_zs_init;
    _Atomic uint64_t rx_pkts;
    _Atomic uint64_t tx_pkts;
    _Atomic uint64_t rx_bytes;
    _Atomic uint64_t tx_bytes;
    _Atomic uint64_t chunks_rx;
    _Atomic uint64_t persona_skills;
    _Atomic uint64_t block_edits;
    _Atomic uint64_t combat_attacks;
    _Atomic uint64_t respawns;
    _Atomic uint64_t rtt_hist[RTT_HIST_BUCKETS];
    _Atomic uint64_t rtt_samples;
} Worker;

static char g_host[64] = "127.0.0.1";
static char g_prefix[16] = "Bot_";
static int g_port = 25670;
static int g_protocol = 777;
static int g_vd = 10;
static int g_num_workers = 16;
static ProtoIds g_pids;
static struct sockaddr_in g_addr;
static cpu_set_t g_bot_cpuset;
static int g_has_cpuset = 0;

static atomic_int g_stop = 0;
static atomic_int g_alive_spawned = 0;
static atomic_int g_connected = 0;
static atomic_int g_closed = 0;
static atomic_int g_disc_login = 0;
static atomic_int g_disc_config = 0;
static atomic_int g_disc_play = 0;
static atomic_int g_disc_io = 0;
static _Atomic uint64_t g_churn_cycles = 0;

/* Runtime behavior controls (milli-units for lock-free atomic reads) */
static atomic_int g_move_mode = MOVE_ORBIT;
static atomic_int g_walk_radius_mm = 64000;
static atomic_int g_walk_speed_mmps = 4300;
static atomic_int g_stream_speed_mmps = 24000;
static atomic_int g_stream_spread_mm = 4096000;
static atomic_int g_churn_pct_milli = 0;
static atomic_int g_actions_mhz = 0;
static atomic_int g_combat_mhz = 0;
static atomic_int g_combat_radius_mm = 8000;
static atomic_int g_survival_explorer_pct = 15;
static atomic_int g_survival_skill_mhz = 2500;
static atomic_int g_survival_flight_mmps = 28000;

static Worker *g_workers = NULL;

static void bot_update_epoll(Worker *w, Bot *b) {
    if (b->fd < 0) return;
    int want = EPOLLIN | EPOLLRDHUP | EPOLLERR | EPOLLHUP;
    if (b->state == ST_CONNECTING || b->tx_len > b->tx_off) want |= EPOLLOUT;
    if (want != b->epoll_mask) {
        struct epoll_event ev;
        ev.events = (uint32_t)want;
        ev.data.ptr = b;
        epoll_ctl(w->epfd, EPOLL_CTL_MOD, b->fd, &ev);
        b->epoll_mask = want;
    }
}

static void bot_close(Worker *w, Bot *b, int reason) {
    if (b->state == ST_CLOSED) return;
    if (b->state == ST_RECONNECT_WAIT) {
        b->state = ST_CLOSED;
        if (reason != 0) atomic_fetch_add(&g_closed, 1);
        return;
    }
    if (b->spawned) {
        atomic_fetch_sub(&g_alive_spawned, 1);
        b->spawned = 0;
    }
    if (b->state != ST_CONNECTING) {
        atomic_fetch_sub(&g_connected, 1);
    }
    b->state = ST_CLOSED;
    atomic_fetch_add(&g_closed, 1);
    if (reason == 1) atomic_fetch_add(&g_disc_login, 1);
    else if (reason == 2) atomic_fetch_add(&g_disc_config, 1);
    else if (reason == 3) atomic_fetch_add(&g_disc_play, 1);
    else if (reason == 4) atomic_fetch_add(&g_disc_io, 1);

    if (b->fd >= 0) {
        epoll_ctl(w->epfd, EPOLL_CTL_DEL, b->fd, NULL);
        close(b->fd);
        b->fd = -1;
    }
    free(b->rx_buf); b->rx_buf = NULL; b->rx_cap = b->rx_len = b->rx_off = 0;
    free(b->tx_buf); b->tx_buf = NULL; b->tx_cap = b->tx_len = b->tx_off = 0;
}

static void bot_churn_disconnect(Worker *w, Bot *b, uint64_t now) {
    if (b->state != ST_PLAY) return;
    if (b->spawned) {
        atomic_fetch_sub(&g_alive_spawned, 1);
        b->spawned = 0;
    }
    atomic_fetch_sub(&g_connected, 1);
    if (b->fd >= 0) {
        epoll_ctl(w->epfd, EPOLL_CTL_DEL, b->fd, NULL);
        close(b->fd);
        b->fd = -1;
    }
    b->rx_len = b->rx_off = 0;
    b->tx_len = b->tx_off = 0;
    b->comp_thresh = -1;
    b->pending_thresh = -1;
    b->sneaking = 0;
    b->state = ST_RECONNECT_WAIT;
    b->reconnect_at_ms = now + 250ULL + (rng_next(&b->rng) % 1250ULL);
    atomic_fetch_add_explicit(&g_churn_cycles, 1, memory_order_relaxed);
}

static int bot_tx_append(Bot *b, const uint8_t *data, size_t len) {
    if (b->tx_off > 0 && b->tx_off == b->tx_len) {
        b->tx_off = b->tx_len = 0;
    }
    if (b->tx_len + len > b->tx_cap) {
        if (b->tx_off > 0) {
            size_t rem = b->tx_len - b->tx_off;
            memmove(b->tx_buf, b->tx_buf + b->tx_off, rem);
            b->tx_len = rem;
            b->tx_off = 0;
        }
        if (b->tx_len + len > b->tx_cap) {
            size_t ncap = b->tx_cap ? b->tx_cap * 2 : 1024;
            while (ncap < b->tx_len + len) ncap *= 2;
            if (ncap > 2 * 1024 * 1024) return -1;
            uint8_t *nb = realloc(b->tx_buf, ncap);
            if (!nb) return -1;
            b->tx_buf = nb;
            b->tx_cap = ncap;
        }
    }
    memcpy(b->tx_buf + b->tx_len, data, len);
    b->tx_len += len;
    return 0;
}

static int bot_send_packet(Worker *w, Bot *b, int32_t pkt_id, const uint8_t *payload, size_t plen) {
    uint8_t id_buf[5];
    int id_len = encode_varint(pkt_id, id_buf);
    size_t inner_len = (size_t)id_len + plen;

    uint8_t hdr[16];
    int hlen = 0;
    if (b->comp_thresh >= 0) {
        if ((int)inner_len >= b->comp_thresh) {
            /* Compress rare large outbound packet */
            uLongf zmax = compressBound((uLong)inner_len);
            uint8_t *tmp_in = malloc(inner_len);
            uint8_t *tmp_z = malloc(zmax);
            if (!tmp_in || !tmp_z) { free(tmp_in); free(tmp_z); return -1; }
            memcpy(tmp_in, id_buf, (size_t)id_len);
            if (plen) memcpy(tmp_in + id_len, payload, plen);
            uLongf zlen = zmax;
            if (compress2(tmp_z, &zlen, tmp_in, (uLong)inner_len, 1) != Z_OK) {
                free(tmp_in); free(tmp_z); return -1;
            }
            uint8_t dlen_buf[5];
            int dlen_n = encode_varint((int32_t)inner_len, dlen_buf);
            uint8_t flen_buf[5];
            int flen_n = encode_varint((int32_t)(dlen_n + (int)zlen), flen_buf);
            int rc = bot_tx_append(b, flen_buf, (size_t)flen_n)
                  || bot_tx_append(b, dlen_buf, (size_t)dlen_n)
                  || bot_tx_append(b, tmp_z, (size_t)zlen);
            free(tmp_in); free(tmp_z);
            if (!rc) atomic_fetch_add_explicit(&w->tx_pkts, 1, memory_order_relaxed);
            return rc ? -1 : 0;
        }
        /* Below threshold: [varint(inner_len + 1)][0x00][id][payload] */
        hlen = encode_varint((int32_t)(inner_len + 1), hdr);
        hdr[hlen++] = 0x00;
        memcpy(hdr + hlen, id_buf, (size_t)id_len);
        hlen += id_len;
    } else {
        hlen = encode_varint((int32_t)inner_len, hdr);
        memcpy(hdr + hlen, id_buf, (size_t)id_len);
        hlen += id_len;
    }
    if (bot_tx_append(b, hdr, (size_t)hlen) != 0) return -1;
    if (plen && bot_tx_append(b, payload, plen) != 0) return -1;
    atomic_fetch_add_explicit(&w->tx_pkts, 1, memory_order_relaxed);
    return 0;
}

static void bot_flush_tx(Worker *w, Bot *b) {
    while (b->fd >= 0 && b->tx_off < b->tx_len) {
        ssize_t n = send(b->fd, b->tx_buf + b->tx_off, b->tx_len - b->tx_off, MSG_NOSIGNAL);
        if (n > 0) {
            atomic_fetch_add_explicit(&w->tx_bytes, (uint64_t)n, memory_order_relaxed);
            b->tx_off += (size_t)n;
            if (b->tx_off == b->tx_len) {
                b->tx_off = b->tx_len = 0;
                break;
            }
        } else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            break;
        } else {
            bot_close(w, b, 4);
            return;
        }
    }
    bot_update_epoll(w, b);
}

static void bot_send_handshake_and_login(Worker *w, Bot *b) {
    /* Handshake 0x00: proto(vi) + host(str) + port(u16be) + intent(vi=2) */
    uint8_t buf[128];
    int o = 0;
    o += encode_varint(g_protocol, buf + o);
    size_t hlen = strlen(g_host);
    o += encode_varint((int32_t)hlen, buf + o);
    memcpy(buf + o, g_host, hlen); o += (int)hlen;
    put_be16(buf + o, (uint16_t)g_port); o += 2;
    o += encode_varint(2, buf + o);
    if (bot_send_packet(w, b, 0x00, buf, (size_t)o) != 0) { bot_close(w, b, 4); return; }

    /* Login Start 0x00: name(str) + uuid(16) */
    o = 0;
    size_t nlen = strlen(b->name);
    o += encode_varint((int32_t)nlen, buf + o);
    memcpy(buf + o, b->name, nlen); o += (int)nlen;
    offline_uuid(b->name, buf + o); o += 16;
    if (bot_send_packet(w, b, 0x00, buf, (size_t)o) != 0) { bot_close(w, b, 4); return; }
    b->state = ST_LOGIN;
    atomic_fetch_add(&g_connected, 1);
    bot_flush_tx(w, b);
}

static void bot_send_client_info(Worker *w, Bot *b) {
    /* Client Information 0x00 in Config state */
    uint8_t ci[64];
    int o = 0;
    const char *loc = "en_us";
    o += encode_varint(5, ci + o);
    memcpy(ci + o, loc, 5); o += 5;
    ci[o++] = (uint8_t)g_vd;
    o += encode_varint(0, ci + o); /* chat mode */
    ci[o++] = 1;                   /* chat colors */
    ci[o++] = 0x7F;                /* displayed skin parts */
    o += encode_varint(1, ci + o); /* main hand */
    ci[o++] = 0;                   /* enable text filtering */
    ci[o++] = 1;                   /* allow server listings */
    o += encode_varint(0, ci + o); /* particle status */
    if (bot_send_packet(w, b, 0x00, ci, (size_t)o) != 0) { bot_close(w, b, 4); return; }
}

static void bot_handle_packet(Worker *w, Bot *b, int32_t pkt_id, const uint8_t *pl, size_t plen) {
    atomic_fetch_add_explicit(&w->rx_pkts, 1, memory_order_relaxed);
    if (b->state == ST_LOGIN) {
        if (pkt_id == 0x03) { /* Set Compression */
            int32_t th = -1;
            if (decode_varint(pl, plen, &th) > 0) {
                if (g_protocol >= 778) b->pending_thresh = th;
                else b->comp_thresh = th;
            }
        } else if (pkt_id == 0x02) { /* Login Success */
            if (bot_send_packet(w, b, 0x03, NULL, 0) != 0) { bot_close(w, b, 4); return; }
            if (g_protocol >= 778 && b->pending_thresh >= 0) {
                b->comp_thresh = b->pending_thresh;
            }
            b->state = ST_CONFIG;
            bot_send_client_info(w, b);
            bot_flush_tx(w, b);
        } else if (pkt_id == 0x00) {
            bot_close(w, b, 1);
        }
        return;
    }

    if (b->state == ST_CONFIG) {
        if (pkt_id == 0x0F) { /* Select Known Packs */
            uint8_t z = 0;
            bot_send_packet(w, b, 0x07, &z, 1);
            bot_flush_tx(w, b);
        } else if (pkt_id == 0x04) { /* Config KeepAlive */
            bot_send_packet(w, b, 0x04, pl, plen);
            bot_flush_tx(w, b);
        } else if (pkt_id == 0x05) { /* Config Ping */
            bot_send_packet(w, b, 0x05, pl, plen);
            bot_flush_tx(w, b);
        } else if (pkt_id == 0x14) { /* Code of Conduct */
            bot_send_packet(w, b, 0x09, NULL, 0);
            bot_flush_tx(w, b);
        } else if (pkt_id == 0x03) { /* Finish Configuration */
            bot_send_packet(w, b, 0x03, NULL, 0);
            b->state = ST_PLAY;
            bot_flush_tx(w, b);
        } else if (pkt_id == 0x02) {
            bot_close(w, b, 2);
        }
        return;
    }

    /* ST_PLAY */
    if (pkt_id == g_pids.cb_keep_alive) {
        bot_send_packet(w, b, 0x1C, pl, plen);
        bot_flush_tx(w, b);
    } else if (pkt_id == g_pids.cb_ping) {
        bot_send_packet(w, b, 0x2D, pl, plen);
        bot_flush_tx(w, b);
    } else if (pkt_id == g_pids.cb_pong_response) {
        if (plen >= 8) {
            uint64_t sent_us = get_be64(pl);
            uint64_t cur_us = now_us();
            if (cur_us >= sent_us) {
                uint64_t rtt_us = cur_us - sent_us;
                if (rtt_us < 60000000ULL) {
                    int bkt = rtt_us_to_bucket(rtt_us);
                    atomic_fetch_add_explicit(&w->rtt_hist[bkt], 1, memory_order_relaxed);
                    atomic_fetch_add_explicit(&w->rtt_samples, 1, memory_order_relaxed);
                }
            }
        }
    } else if (pkt_id == g_pids.cb_add_entity) {
        int32_t eid = 0;
        int en = decode_varint(pl, plen, &eid);
        /* Only record offline-mode player entities (UUID v3: version nibble == 0x30) so melee never hits items/arrows */
        if (en > 0 && eid > 0 && (size_t)en + 16 <= plen && ((pl[en + 6] & 0xF0) == 0x30)) {
            b->nearby_eids[b->nearby_eid_cursor] = eid;
            b->nearby_eid_cursor = (uint8_t)((b->nearby_eid_cursor + 1U) % MAX_NEARBY_EIDS);
            if (b->nearby_eid_count < MAX_NEARBY_EIDS) {
                b->nearby_eid_count++;
            }
        }
    } else if (pkt_id == g_pids.cb_level_chunk) {
        atomic_fetch_add_explicit(&w->chunks_rx, 1, memory_order_relaxed);
    } else if (pkt_id == g_pids.cb_chunk_batch_finished) {
        uint8_t fbuf[4];
        put_be_f32(fbuf, 25.0f);
        bot_send_packet(w, b, 0x0B, fbuf, 4);
        bot_flush_tx(w, b);
    } else if (pkt_id == g_pids.cb_combat_kill) {
        /* Auto-respawn in survival mode: ServerboundClientCommandPacket (0x0C), action=0 (PERFORM_RESPAWN) */
        uint8_t rcmd = 0;
        if (bot_send_packet(w, b, 0x0C, &rcmd, 1) == 0) {
            atomic_fetch_add_explicit(&w->respawns, 1, memory_order_relaxed);
            bot_flush_tx(w, b);
        }
    } else if (pkt_id == g_pids.cb_set_health) {
        if (plen >= 4) {
            float hp = get_be_f32(pl);
            if (hp <= 0.0f) {
                uint8_t rcmd = 0;
                if (bot_send_packet(w, b, 0x0C, &rcmd, 1) == 0) {
                    atomic_fetch_add_explicit(&w->respawns, 1, memory_order_relaxed);
                    bot_flush_tx(w, b);
                }
            }
        }
    } else if (pkt_id == g_pids.cb_player_pos) {
        int32_t tp_id = 0;
        int n = decode_varint(pl, plen, &tp_id);
        if (n > 0 && (size_t)n + 60 <= plen) {
            const uint8_t *p = pl + n;
            double px = get_be_f64(p);
            double py = get_be_f64(p + 8);
            double pz = get_be_f64(p + 16);
            /* skip dx, dy, dz (24 bytes) */
            float yaw = get_be_f32(p + 48);
            float pitch = get_be_f32(p + 52);
            uint32_t flags = get_be32(p + 56);
            b->x = (flags & 0x01) ? (b->x + px) : px;
            b->y = (flags & 0x02) ? (b->y + py) : py;
            b->z = (flags & 0x04) ? (b->z + pz) : pz;
            b->yaw = (flags & 0x08) ? (b->yaw + yaw) : yaw;
            b->pitch = (flags & 0x10) ? (b->pitch + pitch) : pitch;
            b->origin_x = b->x;
            b->origin_y = b->y;
            b->origin_z = b->z;
            b->phys_vx = 0.0;
            b->phys_vz = 0.0;
            b->last_sent_yaw = b->yaw;
            b->last_sent_pitch = b->pitch;
            b->sent_input_flags = 0xFFU;
            b->angle0 = b->angle;
            if (b->vx == 0.0 && b->vz == 0.0) {
                b->vx = cos(b->angle0);
                b->vz = sin(b->angle0);
            }

            uint8_t cbuf[40];
            int co = encode_varint(tp_id, cbuf);
            put_be_f64(cbuf + co, b->x); co += 8;
            put_be_f64(cbuf + co, b->y); co += 8;
            put_be_f64(cbuf + co, b->z); co += 8;
            put_be_f32(cbuf + co, b->yaw); co += 4;
            put_be_f32(cbuf + co, b->pitch); co += 4;
            bot_send_packet(w, b, 0x00, cbuf, (size_t)co);
            if (!b->spawned) {
                bot_send_packet(w, b, 0x2C, NULL, 0); /* Player Loaded */
                b->spawned = 1;
                atomic_fetch_add(&g_alive_spawned, 1);
            }
            bot_flush_tx(w, b);
        }
    } else if (pkt_id == g_pids.cb_disconnect) {
        bot_close(w, b, 3);
    }
}

static void bot_process_rx(Worker *w, Bot *b) {
    while (b->state != ST_CLOSED) {
        size_t avail = b->rx_len - b->rx_off;
        if (avail == 0) break;
        const uint8_t *cur = b->rx_buf + b->rx_off;
        int32_t pkt_len = 0;
        int vlen = decode_varint(cur, avail, &pkt_len);
        if (vlen == 0) break;
        if (vlen < 0 || pkt_len < 0 || pkt_len > 16 * 1024 * 1024) {
            bot_close(w, b, 4);
            return;
        }
        if (avail < (size_t)vlen + (size_t)pkt_len) break;

        const uint8_t *frame = cur + vlen;
        size_t flen = (size_t)pkt_len;
        b->rx_off += (size_t)vlen + flen;

        if (b->comp_thresh >= 0) {
            int32_t data_len = 0;
            int dn = decode_varint(frame, flen, &data_len);
            if (dn <= 0 || data_len < 0) { bot_close(w, b, 4); return; }
            const uint8_t *body = frame + dn;
            size_t blen = flen - (size_t)dn;
            if (data_len == 0) {
                int32_t pkt_id = 0;
                int idn = decode_varint(body, blen, &pkt_id);
                if (idn <= 0) { bot_close(w, b, 4); return; }
                /* Ultra-fast skip in PLAY for non-control packets */
                if (b->state == ST_PLAY &&
                    pkt_id != g_pids.cb_keep_alive &&
                    pkt_id != g_pids.cb_ping &&
                    pkt_id != g_pids.cb_pong_response &&
                    pkt_id != g_pids.cb_add_entity &&
                    pkt_id != g_pids.cb_level_chunk &&
                    pkt_id != g_pids.cb_chunk_batch_finished &&
                    pkt_id != g_pids.cb_combat_kill &&
                    pkt_id != g_pids.cb_set_health &&
                    pkt_id != g_pids.cb_player_pos &&
                    pkt_id != g_pids.cb_disconnect) {
                    atomic_fetch_add_explicit(&w->rx_pkts, 1, memory_order_relaxed);
                    continue;
                }
                bot_handle_packet(w, b, pkt_id, body + idn, blen - (size_t)idn);
            } else {
                /* Compressed packet: in PLAY peek packet ID of large payloads (>4 KiB) without full inflate */
                if (b->state == ST_PLAY && data_len > 4096) {
                    atomic_fetch_add_explicit(&w->rx_pkts, 1, memory_order_relaxed);
                    if (w->peek_zs_init && inflateReset(&w->peek_zs) == Z_OK) {
                        uint8_t head[8];
                        w->peek_zs.next_in = (Bytef *)body;
                        w->peek_zs.avail_in = (uInt)blen;
                        w->peek_zs.next_out = head;
                        w->peek_zs.avail_out = sizeof(head);
                        int prc = inflate(&w->peek_zs, Z_SYNC_FLUSH);
                        size_t got = sizeof(head) - w->peek_zs.avail_out;
                        if ((prc == Z_OK || prc == Z_STREAM_END || prc == Z_BUF_ERROR) && got > 0) {
                            int32_t pid = 0;
                            if (decode_varint(head, got, &pid) > 0 && pid == g_pids.cb_level_chunk) {
                                atomic_fetch_add_explicit(&w->chunks_rx, 1, memory_order_relaxed);
                            }
                        }
                    }
                    continue;
                }
                if ((size_t)data_len > w->inflate_cap) {
                    size_t ncap = (size_t)data_len + 4096;
                    uint8_t *nb = realloc(w->inflate_buf, ncap);
                    if (!nb) { bot_close(w, b, 4); return; }
                    w->inflate_buf = nb;
                    w->inflate_cap = ncap;
                }
                uLongf dlen = (uLongf)data_len;
                if (uncompress(w->inflate_buf, &dlen, body, (uLong)blen) != Z_OK) {
                    bot_close(w, b, 4);
                    return;
                }
                int32_t pkt_id = 0;
                int idn = decode_varint(w->inflate_buf, (size_t)dlen, &pkt_id);
                if (idn <= 0) { bot_close(w, b, 4); return; }
                bot_handle_packet(w, b, pkt_id, w->inflate_buf + idn, (size_t)dlen - (size_t)idn);
            }
        } else {
            int32_t pkt_id = 0;
            int idn = decode_varint(frame, flen, &pkt_id);
            if (idn <= 0) { bot_close(w, b, 4); return; }
            if (b->state == ST_PLAY &&
                pkt_id != g_pids.cb_keep_alive &&
                pkt_id != g_pids.cb_ping &&
                pkt_id != g_pids.cb_pong_response &&
                pkt_id != g_pids.cb_add_entity &&
                pkt_id != g_pids.cb_level_chunk &&
                pkt_id != g_pids.cb_chunk_batch_finished &&
                pkt_id != g_pids.cb_combat_kill &&
                pkt_id != g_pids.cb_set_health &&
                pkt_id != g_pids.cb_player_pos &&
                pkt_id != g_pids.cb_disconnect) {
                atomic_fetch_add_explicit(&w->rx_pkts, 1, memory_order_relaxed);
                continue;
            }
            bot_handle_packet(w, b, pkt_id, frame + idn, flen - (size_t)idn);
        }
    }
    if (b->state != ST_CLOSED) {
        if (b->rx_off == b->rx_len) {
            b->rx_off = b->rx_len = 0;
        } else if (b->rx_off > 32768) {
            size_t rem = b->rx_len - b->rx_off;
            memmove(b->rx_buf, b->rx_buf + b->rx_off, rem);
            b->rx_len = rem;
            b->rx_off = 0;
        }
    }
}

static void bot_read(Worker *w, Bot *b) {
    for (;;) {
        if (b->rx_len == b->rx_cap) {
            if (b->rx_off > 0) {
                size_t rem = b->rx_len - b->rx_off;
                memmove(b->rx_buf, b->rx_buf + b->rx_off, rem);
                b->rx_len = rem;
                b->rx_off = 0;
            }
            if (b->rx_len == b->rx_cap) {
                size_t ncap = b->rx_cap ? b->rx_cap * 2 : 65536;
                if (ncap > 16 * 1024 * 1024) { bot_close(w, b, 4); return; }
                uint8_t *nb = realloc(b->rx_buf, ncap);
                if (!nb) { bot_close(w, b, 4); return; }
                b->rx_buf = nb;
                b->rx_cap = ncap;
            }
        }
        ssize_t n = recv(b->fd, b->rx_buf + b->rx_len, b->rx_cap - b->rx_len, 0);
        if (n > 0) {
            atomic_fetch_add_explicit(&w->rx_bytes, (uint64_t)n, memory_order_relaxed);
            b->rx_len += (size_t)n;
            bot_process_rx(w, b);
            if (b->state == ST_CLOSED) return;
        } else if (n == 0) {
            bot_close(w, b, 4);
            return;
        } else {
            if (errno == EAGAIN || errno == EWOULDBLOCK) return;
            bot_close(w, b, 4);
            return;
        }
    }
}

static int bot_open_socket(Worker *w, Bot *b) {
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        return -1;
    }
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));

    int rc = connect(fd, (struct sockaddr *)&g_addr, sizeof(g_addr));
    if (rc < 0 && errno != EINPROGRESS) {
        close(fd);
        return -1;
    }
    b->fd = fd;
    b->state = ST_CONNECTING;
    b->comp_thresh = -1;
    b->pending_thresh = -1;
    if (!b->rx_buf) {
        b->rx_cap = 65536;
        b->rx_buf = malloc(b->rx_cap);
        b->rx_len = b->rx_off = 0;
    }
    if (!b->tx_buf) {
        b->tx_cap = 1024;
        b->tx_buf = malloc(b->tx_cap);
        b->tx_len = b->tx_off = 0;
    }

    struct epoll_event ev;
    b->epoll_mask = EPOLLIN | EPOLLOUT | EPOLLRDHUP | EPOLLERR | EPOLLHUP;
    ev.events = (uint32_t)b->epoll_mask;
    ev.data.ptr = b;
    epoll_ctl(w->epfd, EPOLL_CTL_ADD, fd, &ev);

    if (rc == 0) {
        bot_send_handshake_and_login(w, b);
    }
    return 0;
}

static void worker_spawn_bot(Worker *w, int idx) {
    Bot *b = calloc(1, sizeof(Bot));
    if (!b) return;
    b->idx = idx;
    b->fd = -1;
    b->state = ST_CONNECTING;
    b->comp_thresh = -1;
    b->pending_thresh = -1;
    b->y = 100.0;
    b->origin_y = 100.0;
    b->angle0 = fmod((double)idx * 0.37, 2.0 * M_PI);
    b->angle = b->angle0;
    b->vx = cos(b->angle0);
    b->vz = sin(b->angle0);
    b->rng = ((uint64_t)(idx + 1) * 6364136223846793005ULL) ^ 0x9E3779B97F4A7C15ULL;
    if (b->rng == 0) b->rng = 1;
    b->next_turn_tick = 30U + (uint32_t)(rng_next(&b->rng) % 60U);
    b->action_phase = (uint8_t)(idx % 3);
    b->hotbar_slot = (uint8_t)(idx % 9);
    b->persona_id = (uint8_t)(1 + (idx % 7));
    b->logs_cnt = 4;
    b->planks_cnt = 16;
    b->cobble_cnt = 32;
    b->torches_cnt = 8;
    b->util_cnt = 2;
    b->yaw_idx = (uint8_t)(idx & 3);
    snprintf(b->name, sizeof(b->name), "%s%04d", g_prefix, idx);

    if (bot_open_socket(w, b) != 0) {
        b->state = ST_CLOSED;
        atomic_fetch_add(&g_closed, 1);
        atomic_fetch_add(&g_disc_io, 1);
        free(b->rx_buf);
        free(b->tx_buf);
        free(b);
        return;
    }

    if (w->bot_count == w->bot_cap) {
        size_t ncap = w->bot_cap ? w->bot_cap * 2 : 128;
        w->bots = realloc(w->bots, ncap * sizeof(Bot *));
        w->bot_cap = ncap;
    }
    w->bots[w->bot_count++] = b;
}

static int bot_send_dig_block(Worker *w, Bot *b, int32_t bx, int32_t by, int32_t bz) {
    uint8_t buf[24];
    uint64_t packed = pack_block_pos(bx, by, bz);
    int o = encode_varint(0, buf); /* START_DESTROY_BLOCK */
    put_be64(buf + o, packed); o += 8;
    buf[o++] = 1; /* UP */
    o += encode_varint(++b->action_seq, buf + o);
    if (bot_send_packet(w, b, 0x29, buf, (size_t)o) != 0) return -1;
    o = encode_varint(2, buf); /* STOP_DESTROY_BLOCK */
    put_be64(buf + o, packed); o += 8;
    buf[o++] = 1;
    o += encode_varint(++b->action_seq, buf + o);
    if (bot_send_packet(w, b, 0x29, buf, (size_t)o) != 0) return -1;
    if (bot_send_packet(w, b, 0x2E, NULL, 0) != 0) return -1;
    atomic_fetch_add_explicit(&w->block_edits, 1, memory_order_relaxed);
    return 0;
}

static int bot_send_use_item_on(Worker *w, Bot *b, int32_t bx, int32_t by, int32_t bz, int face) {
    uint8_t buf[40];
    int o = encode_varint(0, buf); /* MAIN_HAND */
    put_be64(buf + o, pack_block_pos(bx, by, bz)); o += 8;
    o += encode_varint(face, buf + o);
    put_be_f32(buf + o, 0.5f); o += 4;
    put_be_f32(buf + o, 1.0f); o += 4;
    put_be_f32(buf + o, 0.5f); o += 4;
    buf[o++] = 0; /* inside */
    buf[o++] = 0; /* worldBorderHit */
    o += encode_varint(++b->action_seq, buf + o);
    if (bot_send_packet(w, b, 0x42, buf, (size_t)o) != 0) return -1;
    atomic_fetch_add_explicit(&w->block_edits, 1, memory_order_relaxed);
    return 0;
}

static int bot_step_survival_persona(Worker *w, Bot *b, int is_explorer, double flight_step) {
    static const int CARDINAL[4][2] = { {1, 0}, {0, 1}, {-1, 0}, {0, -1} };
    int8_t ctx[16];
    int enclosed = (b->planks_cnt >> 2);
    if (enclosed > 4) enclosed = 4;
    ctx[0] = 127;
    ctx[1] = clamp_i8((enclosed * 64) - 127);
    ctx[2] = clamp_i8(-127 + (b->planks_cnt < 8 ? b->planks_cnt : 8) * 32);
    ctx[3] = 127;
    int eff_light = 4 + b->torches_cnt * 5;
    if (eff_light > 15) eff_light = 15;
    ctx[4] = clamp_i8((7 - eff_light) * 18);
    int depth = (64 - (int)b->y);
    if (depth < 0) depth = 0;
    ctx[5] = clamp_i8(depth * 2);
    ctx[6] = sat_ratio_i8(b->planks_cnt + b->cobble_cnt, 32);
    ctx[7] = sat_ratio_i8(b->logs_cnt, 12);
    ctx[8] = sat_ratio_i8(b->torches_cnt, 8);
    ctx[9] = sat_ratio_i8(b->util_cnt, 4);
    ctx[10] = sat_ratio_i8(b->ores_cnt, 12);
    ctx[11] = (b->logs_cnt < 8 || b->y < 56.0) ? 96 : -64;
    ctx[12] = (b->container_open || b->util_cnt > 0) ? 96 : -64;
    int dist_anchor = (int)(fabs(b->x - b->origin_x) + fabs(b->z - b->origin_z));
    ctx[13] = sat_ratio_i8(dist_anchor, 16);
    ctx[14] = sat_ratio_i8(b->stalled_steps, 8);
    ctx[15] = 16;

    int pid = is_explorer ? 0 : (int)b->persona_id;
    uint32_t ur = (uint32_t)(rng_next(&b->rng) >> 32);
    int skill = persona_select_action(PERSONA_WEIGHTS[pid & 7], ctx, 10, ur);
    b->skill_step++;
    atomic_fetch_add_explicit(&w->persona_skills, 1, memory_order_relaxed);

    if (is_explorer) {
        if ((b->skill_step % 8U) == 0U) {
            int32_t bx = (int32_t)floor(b->x);
            int32_t by = (int32_t)floor(b->y) - 1;
            if (by < -60) by = -60;
            int32_t bz = (int32_t)floor(b->z);
            if (bot_send_dig_block(w, b, bx, by, bz) != 0) return -1;
            if (bot_send_use_item_on(w, b, bx, by, bz, 1) != 0) return -1;
        }
        (void)flight_step;
        return 0;
    }

    int dx = CARDINAL[b->yaw_idx & 3][0];
    int dz = CARDINAL[b->yaw_idx & 3][1];
    int32_t bx = (int32_t)floor(b->x) + dx;
    int32_t by = (int32_t)floor(b->y);
    int32_t bz = (int32_t)floor(b->z) + dz;

    switch (skill) {
        case 1:
        case 2:
            b->vx = (b->origin_x - b->x);
            b->vz = (b->origin_z - b->z);
            {
                double mag = sqrt(b->vx * b->vx + b->vz * b->vz);
                if (mag > 0.01) { b->vx /= mag; b->vz /= mag; }
                else { b->vx = (double)dx; b->vz = (double)dz; }
            }
            b->stalled_steps = 0;
            break;
        case 3:
            b->yaw_idx = (uint8_t)((b->yaw_idx + 1U) & 3U);
            b->vx = (double)CARDINAL[b->yaw_idx][0];
            b->vz = (double)CARDINAL[b->yaw_idx][1];
            if (!b->sprinting) {
                b->sprinting = 1;
                uint8_t inp = 0x08U;
                if (bot_send_packet(w, b, 0x2B, &inp, 1) != 0) return -1;
            }
            b->stalled_steps = 0;
            break;
        case 4:
        case 5:
        case 6:
            {
                uint8_t sbuf[2];
                put_be16(sbuf, 0);
                if (bot_send_packet(w, b, 0x36, sbuf, 2) != 0) return -1;
                if (bot_send_dig_block(w, b, bx, (skill == 5) ? (by - 1) : by, bz) != 0) return -1;
                if (b->cobble_cnt < 64) b->cobble_cnt += 2;
                if (b->ores_cnt < 32) b->ores_cnt += 1;
                b->stalled_steps = 0;
            }
            break;
        case 8:
        case 9:
        case 10:
        case 11:
        case 12:
        case 13:
        case 14:
            {
                uint16_t slot = (skill == 11) ? 3U : 2U;
                uint8_t sbuf[2];
                put_be16(sbuf, slot);
                if (bot_send_packet(w, b, 0x36, sbuf, 2) != 0) return -1;
                if (bot_send_use_item_on(w, b, bx, by - 1, bz, 1) != 0) return -1;
                if (skill == 11 && b->torches_cnt > 0) b->torches_cnt--;
                else if (b->cobble_cnt > 0) b->cobble_cnt--;
                if (skill >= 12) b->container_open = 1;
                b->stalled_steps = 0;
            }
            break;
        case 7:
        case 15:
            {
                uint8_t sbuf[2];
                b->hotbar_slot = (uint8_t)((b->hotbar_slot + 1U) % 9U);
                put_be16(sbuf, (uint16_t)b->hotbar_slot);
                if (bot_send_packet(w, b, 0x36, sbuf, 2) != 0) return -1;
                uint8_t cid = 0;
                if (bot_send_packet(w, b, 0x13, &cid, 1) != 0) return -1;
                b->container_open = 0;
                if (b->planks_cnt < 64) b->planks_cnt += 4;
                if (b->torches_cnt < 16) b->torches_cnt += 2;
                b->stalled_steps = 0;
            }
            break;
        default:
            if (b->stalled_steps < 16) b->stalled_steps++;
            break;
    }
    return 0;
}

static void worker_tick_20hz(Worker *w) {
    uint8_t pos_rot[33];
    const uint64_t now = now_ms();
    const int mode = atomic_load_explicit(&g_move_mode, memory_order_relaxed);
    const double walk_radius = (double)atomic_load_explicit(&g_walk_radius_mm, memory_order_relaxed) * 0.001;
    const double walk_step = ((double)atomic_load_explicit(&g_walk_speed_mmps, memory_order_relaxed) * 0.001) / 20.0;
    const double stream_step = ((double)atomic_load_explicit(&g_stream_speed_mmps, memory_order_relaxed) * 0.001) / 20.0;
    const double stream_spread = (double)atomic_load_explicit(&g_stream_spread_mm, memory_order_relaxed) * 0.001;
    const int churn_milli = atomic_load_explicit(&g_churn_pct_milli, memory_order_relaxed);
    const int actions_mhz = atomic_load_explicit(&g_actions_mhz, memory_order_relaxed);
    const int combat_mhz = atomic_load_explicit(&g_combat_mhz, memory_order_relaxed);
    const int surv_exp_pct = atomic_load_explicit(&g_survival_explorer_pct, memory_order_relaxed);
    const int surv_skill_mhz = atomic_load_explicit(&g_survival_skill_mhz, memory_order_relaxed);
    const double surv_flight_step = ((double)atomic_load_explicit(&g_survival_flight_mmps, memory_order_relaxed) * 0.001) / 20.0;
    uint64_t churn_thresh = 0;
    if (churn_milli > 0) {
        double p = ((double)churn_milli / 100000.0) / 1200.0;
        if (p > 0.5) p = 0.5;
        churn_thresh = (uint64_t)(p * 16777216.0);
        if (churn_thresh == 0) churn_thresh = 1;
    }

    for (size_t i = 0; i < w->bot_count; i++) {
        Bot *b = w->bots[i];
        if (b->state == ST_RECONNECT_WAIT) {
            if (now >= b->reconnect_at_ms) {
                if (bot_open_socket(w, b) != 0) {
                    b->reconnect_at_ms = now + 500ULL;
                }
            }
            continue;
        }
        if (b->state != ST_PLAY || !b->spawned) continue;

        if (churn_thresh > 0 && (rng_next(&b->rng) & 0xFFFFFFULL) < churn_thresh) {
            bot_churn_disconnect(w, b, now);
            continue;
        }

        b->tick_cnt++;
        int is_surv_explorer = (mode == MOVE_SURVIVAL) && (surv_exp_pct > 0) && (((b->idx * 37) % 100) < surv_exp_pct);
        if (mode == MOVE_ORBIT) {
            b->angle += 0.06;
            b->x = b->origin_x + (cos(b->angle) - cos(b->angle0)) * 0.10;
            b->z = b->origin_z + (sin(b->angle) - sin(b->angle0)) * 0.10;
            double deg = fmod(b->angle * (180.0 / M_PI) + 90.0, 360.0);
            if (deg < 0) deg += 360.0;
            b->yaw = (float)deg;
        } else if (mode == MOVE_WALK || (mode == MOVE_SURVIVAL && !is_surv_explorer)) {
            double rad = (mode == MOVE_SURVIVAL) ? 36.0 : walk_radius;
            double step_len = (mode == MOVE_SURVIVAL) ? (4.3 / 20.0) : walk_step;
            if (b->tick_cnt >= b->next_turn_tick) {
                double delta = ((double)(rng_next(&b->rng) & 0xFFFFULL) / 65535.0 - 0.5) * 1.2;
                double ang = atan2(b->vz, b->vx) + delta;
                b->vx = cos(ang);
                b->vz = sin(ang);
                b->next_turn_tick = b->tick_cnt + 25U + (uint32_t)(rng_next(&b->rng) % 50U);
            }
            b->x += b->vx * step_len;
            b->z += b->vz * step_len;
            if (b->x > b->origin_x + rad) {
                b->x = b->origin_x + rad;
                b->vx = -fabs(b->vx);
            } else if (b->x < b->origin_x - rad) {
                b->x = b->origin_x - rad;
                b->vx = fabs(b->vx);
            }
            if (b->z > b->origin_z + rad) {
                b->z = b->origin_z + rad;
                b->vz = -fabs(b->vz);
            } else if (b->z < b->origin_z - rad) {
                b->z = b->origin_z - rad;
                b->vz = fabs(b->vz);
            }
            double deg = atan2(-b->vx, b->vz) * (180.0 / M_PI);
            if (deg < 0) deg += 360.0;
            b->yaw = (float)deg;
        } else if (mode == MOVE_VANILLA_WALK) {
            if (actions_mhz > 0) {
                b->action_acc += (uint32_t)actions_mhz;
                if (b->action_acc >= 20000U) {
                    b->action_acc -= 20000U;
                    int arc = 0;
                    if (b->action_phase == 0) {
                        b->sneaking ^= 1U;
                    } else if (b->action_phase == 1) {
                        arc = bot_send_packet(w, b, 0x2E, NULL, 0);
                    } else {
                        b->hotbar_slot = (uint8_t)((b->hotbar_slot + 1U) % 9U);
                        uint8_t sbuf[2];
                        put_be16(sbuf, (uint16_t)b->hotbar_slot);
                        arc = bot_send_packet(w, b, 0x36, sbuf, 2);
                    }
                    b->action_phase = (uint8_t)((b->action_phase + 1U) % 3U);
                    if (arc != 0) {
                        bot_close(w, b, 4);
                        continue;
                    }
                }
            }
            uint8_t want_inp = (uint8_t)(0x01U | (b->sneaking ? 0x20U : 0x00U));
            if (want_inp != b->sent_input_flags) {
                if (bot_send_packet(w, b, 0x2B, &want_inp, 1) != 0) {
                    bot_close(w, b, 4);
                    continue;
                }
                b->sent_input_flags = want_inp;
            }
            if (fabs(b->x - b->origin_x) > walk_radius || fabs(b->z - b->origin_z) > walk_radius) {
                double dx_in = b->origin_x - b->x;
                double dz_in = b->origin_z - b->z;
                double deg = atan2(-dx_in, dz_in) * (180.0 / M_PI);
                if (deg < 0.0) deg += 360.0;
                b->yaw = (float)deg;
                b->next_turn_tick = b->tick_cnt + 40U;
            } else if (b->tick_cnt >= b->next_turn_tick) {
                double delta = ((double)(rng_next(&b->rng) & 0xFFFFULL) / 65535.0 - 0.5) * 90.0;
                double deg = fmod((double)b->yaw + delta + 360.0, 360.0);
                b->yaw = (float)deg;
                b->next_turn_tick = b->tick_cnt + 35U + (uint32_t)(rng_next(&b->rng) % 50U);
            }
            float fwd = 0.98f;
            if (b->sneaking) fwd *= 0.3f;
            if (b->bow_draw_ticks > 0) fwd *= 0.2f;
            float block_friction = 0.6f;
            float friction_factor = 0.1f;
            float yrad = b->yaw * (float)(M_PI / 180.0);
            float fsin = sinf(yrad);
            float fcos = cosf(yrad);
            double accel = (double)fwd * (double)friction_factor;
            b->phys_vx += (double)(-fsin) * accel;
            b->phys_vz += (double)( fcos) * accel;
            b->x += b->phys_vx;
            b->z += b->phys_vz;
            double drag = (double)(block_friction * 0.91f);
            b->phys_vx *= drag;
            b->phys_vz *= drag;
            if ((b->phys_vx * b->phys_vx + b->phys_vz * b->phys_vz) < 9.0e-6) {
                b->phys_vx = 0.0;
                b->phys_vz = 0.0;
            }
        } else {
            double step_len = (mode == MOVE_SURVIVAL) ? surv_flight_step : stream_step;
            double spr = (mode == MOVE_SURVIVAL) ? 24000.0 : stream_spread;
            b->x += b->vx * step_len;
            b->z += b->vz * step_len;
            if (spr > 16.0) {
                if (b->x > b->origin_x + spr) {
                    b->x = b->origin_x + spr;
                    b->vx = -fabs(b->vx);
                } else if (b->x < b->origin_x - spr) {
                    b->x = b->origin_x - spr;
                    b->vx = fabs(b->vx);
                }
                if (b->z > b->origin_z + spr) {
                    b->z = b->origin_z + spr;
                    b->vz = -fabs(b->vz);
                } else if (b->z < b->origin_z - spr) {
                    b->z = b->origin_z - spr;
                    b->vz = fabs(b->vz);
                }
            }
            double deg = atan2(-b->vx, b->vz) * (180.0 / M_PI);
            if (deg < 0) deg += 360.0;
            b->yaw = (float)deg;
        }

        if (mode == MOVE_VANILLA_WALK && b->yaw == b->last_sent_yaw && b->pitch == b->last_sent_pitch) {
            uint8_t pos_only[25];
            put_be_f64(pos_only, b->x);
            put_be_f64(pos_only + 8, b->y);
            put_be_f64(pos_only + 16, b->z);
            pos_only[24] = 1;
            if (bot_send_packet(w, b, 0x1E, pos_only, 25) != 0) {
                bot_close(w, b, 4);
                continue;
            }
        } else {
            put_be_f64(pos_rot, b->x);
            put_be_f64(pos_rot + 8, b->y);
            put_be_f64(pos_rot + 16, b->z);
            put_be_f32(pos_rot + 24, b->yaw);
            put_be_f32(pos_rot + 28, b->pitch);
            pos_rot[32] = (mode == MOVE_STREAM || is_surv_explorer) ? 0 : 1;
            if (bot_send_packet(w, b, 0x1F, pos_rot, 33) != 0) {
                bot_close(w, b, 4);
                continue;
            }
            b->last_sent_yaw = b->yaw;
            b->last_sent_pitch = b->pitch;
        }

        if (mode == MOVE_SURVIVAL && surv_skill_mhz > 0) {
            b->skill_acc += (uint32_t)surv_skill_mhz;
            if (b->skill_acc >= 20000U) {
                b->skill_acc -= 20000U;
                if (bot_step_survival_persona(w, b, is_surv_explorer, surv_flight_step) != 0) {
                    bot_close(w, b, 4);
                    continue;
                }
            }
        }

        if (actions_mhz > 0 && mode != MOVE_VANILLA_WALK) {
            b->action_acc += (uint32_t)actions_mhz;
            if (b->action_acc >= 20000U) {
                b->action_acc -= 20000U;
                int arc = 0;
                if (b->action_phase == 0) {
                    b->sneaking ^= 1U;
                    uint8_t inp = (uint8_t)((mode == MOVE_VANILLA_WALK ? 0x01U : 0x00U) | (b->sneaking ? 0x20U : 0x00U));
                    b->sent_input_flags = inp;
                    arc = bot_send_packet(w, b, 0x2B, &inp, 1);
                } else if (b->action_phase == 1) {
                    arc = bot_send_packet(w, b, 0x2E, NULL, 0);
                } else {
                    b->hotbar_slot = (uint8_t)((b->hotbar_slot + 1U) % 9U);
                    uint8_t sbuf[2];
                    put_be16(sbuf, (uint16_t)b->hotbar_slot);
                    arc = bot_send_packet(w, b, 0x36, sbuf, 2);
                }
                b->action_phase = (uint8_t)((b->action_phase + 1U) % 3U);
                if (arc != 0) {
                    bot_close(w, b, 4);
                    continue;
                }
            }
        }

        if (combat_mhz > 0) {
            if (b->bow_draw_ticks > 0) {
                b->bow_draw_ticks--;
                if (b->bow_draw_ticks == 0) {
                    uint8_t rbuf[20];
                    int ro = 0;
                    ro += encode_varint(5, rbuf + ro);
                    put_be64(rbuf + ro, 0ULL); ro += 8;
                    rbuf[ro++] = 0;
                    ro += encode_varint(++b->action_seq, rbuf + ro);
                    if (bot_send_packet(w, b, 0x29, rbuf, (size_t)ro) != 0) {
                        bot_close(w, b, 4);
                        continue;
                    }
                    uint8_t sbuf[2];
                    put_be16(sbuf, 0);
                    if (bot_send_packet(w, b, 0x36, sbuf, 2) != 0) {
                        bot_close(w, b, 4);
                        continue;
                    }
                }
            } else {
                b->combat_acc += (uint32_t)combat_mhz;
                if (b->combat_acc >= 20000U) {
                    b->combat_acc -= 20000U;
                    int crc = 0;
                    if (b->nearby_eid_count > 0 && ((b->tick_cnt + (uint32_t)b->idx) % 4U) != 0U) {
                        if (mode == MOVE_SURVIVAL) {
                            uint8_t sbuf[2];
                            put_be16(sbuf, 4);
                            crc = bot_send_packet(w, b, 0x36, sbuf, 2);
                        }
                        uint32_t pick = (uint32_t)(rng_next(&b->rng) % b->nearby_eid_count);
                        int32_t target_eid = b->nearby_eids[pick];
                        uint8_t abuf[8];
                        int ao = encode_varint(target_eid, abuf);
                        if (crc == 0) {
                            crc = bot_send_packet(w, b, 0x01, abuf, (size_t)ao);
                        }
                        if (crc == 0) {
                            crc = bot_send_packet(w, b, 0x2E, NULL, 0);
                            atomic_fetch_add_explicit(&w->combat_attacks, 1, memory_order_relaxed);
                        }
                    } else {
                        uint8_t sbuf[2];
                        put_be16(sbuf, (mode == MOVE_SURVIVAL) ? 5U : 1U);
                        crc = bot_send_packet(w, b, 0x36, sbuf, 2);
                        if (crc == 0) {
                            uint8_t ubuf[20];
                            int uo = 0;
                            uo += encode_varint(0, ubuf + uo);
                            uo += encode_varint(++b->action_seq, ubuf + uo);
                            put_be_f32(ubuf + uo, b->yaw); uo += 4;
                            put_be_f32(ubuf + uo, -10.0f); uo += 4;
                            crc = bot_send_packet(w, b, 0x43, ubuf, (size_t)uo);
                            b->bow_draw_ticks = 8;
                            atomic_fetch_add_explicit(&w->combat_attacks, 1, memory_order_relaxed);
                        }
                    }
                    if (crc != 0) {
                        bot_close(w, b, 4);
                        continue;
                    }
                }
            }
        }

        if (((b->tick_cnt + (uint32_t)b->idx) % 10U) == 0U) {
            uint8_t pbuf[8];
            put_be64(pbuf, now_us());
            if (bot_send_packet(w, b, 0x26, pbuf, 8) != 0) {
                bot_close(w, b, 4);
                continue;
            }
        }

        if (bot_send_packet(w, b, 0x0D, NULL, 0) != 0) {
            bot_close(w, b, 4);
            continue;
        }
        bot_flush_tx(w, b);
    }
}

static void *worker_main(void *arg) {
    Worker *w = (Worker *)arg;
    if (g_has_cpuset) {
        pthread_setaffinity_np(pthread_self(), sizeof(cpu_set_t), &g_bot_cpuset);
    }
    struct epoll_event events[256];
    uint64_t next_tick = now_ms() + 50;

    while (!atomic_load(&g_stop)) {
        uint64_t t = now_ms();
        int timeout = (t >= next_tick) ? 0 : (int)(next_tick - t);
        if (timeout > 50) timeout = 50;
        int n = epoll_wait(w->epfd, events, 256, timeout);
        for (int i = 0; i < n; i++) {
            if (events[i].data.ptr == NULL) {
                uint8_t drain[64];
                while (read(w->pipe_r, drain, sizeof(drain)) > 0) {}
                int *ids = NULL;
                size_t cnt = 0;
                pthread_mutex_lock(&w->q_mu);
                if (w->pending_count > 0) {
                    cnt = w->pending_count;
                    ids = malloc(cnt * sizeof(int));
                    memcpy(ids, w->pending_ids, cnt * sizeof(int));
                    w->pending_count = 0;
                }
                pthread_mutex_unlock(&w->q_mu);
                for (size_t k = 0; k < cnt; k++) {
                    worker_spawn_bot(w, ids[k]);
                }
                free(ids);
                continue;
            }
            Bot *b = (Bot *)events[i].data.ptr;
            if (b->state == ST_CLOSED) continue;
            uint32_t ev = events[i].events;
            if (ev & (EPOLLERR | EPOLLHUP)) {
                bot_close(w, b, 4);
                continue;
            }
            if (b->state == ST_CONNECTING && (ev & EPOLLOUT)) {
                int err = 0; socklen_t elen = sizeof(err);
                if (getsockopt(b->fd, SOL_SOCKET, SO_ERROR, &err, &elen) < 0 || err != 0) {
                    bot_close(w, b, 4);
                    continue;
                }
                bot_send_handshake_and_login(w, b);
                if (b->state == ST_CLOSED) continue;
            }
            if (ev & EPOLLIN) {
                bot_read(w, b);
                if (b->state == ST_CLOSED) continue;
            }
            if (ev & EPOLLOUT) {
                bot_flush_tx(w, b);
                if (b->state == ST_CLOSED) continue;
            }
            if (ev & EPOLLRDHUP) {
                bot_close(w, b, 4);
            }
        }
        t = now_ms();
        if (t >= next_tick) {
            worker_tick_20hz(w);
            next_tick = t + 50;
        }
    }

    for (size_t i = 0; i < w->bot_count; i++) {
        bot_close(w, w->bots[i], 0);
        free(w->bots[i]);
    }
    free(w->bots);
    free(w->pending_ids);
    free(w->inflate_buf);
    if (w->peek_zs_init) inflateEnd(&w->peek_zs);
    close(w->epfd);
    close(w->pipe_r);
    close(w->pipe_w);
    return NULL;
}

static void parse_cpuset(const char *spec) {
    CPU_ZERO(&g_bot_cpuset);
    const char *p = spec;
    while (*p) {
        int a = atoi(p);
        while (*p && *p != ',' && *p != '-') p++;
        if (*p == '-') {
            p++;
            int b = atoi(p);
            for (int c = a; c <= b && c < CPU_SETSIZE; c++) CPU_SET(c, &g_bot_cpuset);
            while (*p && *p != ',') p++;
        } else {
            if (a >= 0 && a < CPU_SETSIZE) CPU_SET(a, &g_bot_cpuset);
        }
        if (*p == ',') p++;
    }
    g_has_cpuset = 1;
}

static int run_self_test(void) {
    uint8_t vbuf[8];
    int32_t vals[4] = { 0, 127, 256, 1234567 };
    for (int i = 0; i < 4; i++) {
        int n = encode_varint(vals[i], vbuf);
        int32_t dec = -1;
        int dn = decode_varint(vbuf, (size_t)n, &dec);
        if (dn != n || dec != vals[i]) {
            fprintf(stderr, "SELF-TEST FAIL: varint %d\n", vals[i]);
            return 1;
        }
    }
    uint64_t bp = pack_block_pos(-17, 120, 42);
    if (bp != ((((uint64_t)((uint32_t)-17 & 0x3FFFFFFU)) << 38) | (42ULL << 12) | 120ULL)) {
        fprintf(stderr, "SELF-TEST FAIL: pack_block_pos\n");
        return 1;
    }
    int8_t ctx[16] = { 127, -64, 0, 127, 54, 0, 127, 85, 127, 64, 0, 96, 96, 16, 0, 16 };
    int counts[16] = {0};
    for (int p = 0; p < 8; p++) {
        for (uint32_t r = 0; r < 64; r++) {
            int a = persona_select_action(PERSONA_WEIGHTS[p], ctx, 10, r * 2654435761U);
            if (a < 0 || a >= 16) {
                fprintf(stderr, "SELF-TEST FAIL: action out of bounds %d\n", a);
                return 1;
            }
            counts[a]++;
        }
    }
    int distinct = 0;
    for (int a = 0; a < 16; a++) {
        if (counts[a] > 0) distinct++;
    }
    if (distinct < 6) {
        fprintf(stderr, "SELF-TEST FAIL: low persona skill diversity (%d)\n", distinct);
        return 1;
    }
    printf("SELF-TEST PASS: varint + pack_block_pos + 8x256 persona Q10 softmax (distinct_skills=%d/16)\n", distinct);
    return 0;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);

    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--self-test")) return run_self_test();
        else if (!strcmp(argv[i], "--host") && i + 1 < argc) snprintf(g_host, sizeof(g_host), "%s", argv[++i]);
        else if (!strcmp(argv[i], "--port") && i + 1 < argc) g_port = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--protocol") && i + 1 < argc) g_protocol = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--vd") && i + 1 < argc) g_vd = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--workers") && i + 1 < argc) g_num_workers = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--cpus") && i + 1 < argc) parse_cpuset(argv[++i]);
        else if (!strcmp(argv[i], "--prefix") && i + 1 < argc) snprintf(g_prefix, sizeof(g_prefix), "%.11s", argv[++i]);
    }

    struct rlimit rl;
    if (getrlimit(RLIMIT_NOFILE, &rl) == 0) {
        rlim_t want = 65536;
        if (rl.rlim_max != RLIM_INFINITY && want > rl.rlim_max) want = rl.rlim_max;
        if (rl.rlim_cur < want) {
            rl.rlim_cur = want;
            setrlimit(RLIMIT_NOFILE, &rl);
        }
    }

    g_pids = get_proto_ids(g_protocol);
    memset(&g_addr, 0, sizeof(g_addr));
    g_addr.sin_family = AF_INET;
    g_addr.sin_port = htons((uint16_t)g_port);
    inet_pton(AF_INET, g_host, &g_addr.sin_addr);

    g_workers = calloc((size_t)g_num_workers, sizeof(Worker));
    for (int i = 0; i < g_num_workers; i++) {
        Worker *w = &g_workers[i];
        w->id = i;
        w->epfd = epoll_create1(EPOLL_CLOEXEC);
        int pfd[2];
        if (pipe2(pfd, O_NONBLOCK | O_CLOEXEC) != 0) { perror("pipe2"); return 1; }
        w->pipe_r = pfd[0];
        w->pipe_w = pfd[1];
        pthread_mutex_init(&w->q_mu, NULL);
        w->inflate_cap = 65536;
        w->inflate_buf = malloc(w->inflate_cap);
        memset(&w->peek_zs, 0, sizeof(w->peek_zs));
        w->peek_zs_init = (inflateInit(&w->peek_zs) == Z_OK);

        struct epoll_event ev;
        ev.events = EPOLLIN;
        ev.data.ptr = NULL;
        epoll_ctl(w->epfd, EPOLL_CTL_ADD, w->pipe_r, &ev);
        pthread_create(&w->thread, NULL, worker_main, w);
    }

    printf("READY\n");
    fflush(stdout);

    int next_idx = 0;
    char line[256];
    while (fgets(line, sizeof(line), stdin)) {
        if (!strncmp(line, "ADD ", 4)) {
            int count = 0, batch = 32, delay_ms = 50, timeout_ms = 30000;
            sscanf(line + 4, "%d %d %d %d", &count, &batch, &delay_ms, &timeout_ms);
            if (batch < 1) batch = 1;
            int target_total = next_idx + count;
            for (int off = 0; off < count; off += batch) {
                int n = (off + batch <= count) ? batch : (count - off);
                for (int k = 0; k < n; k++) {
                    int idx = next_idx++;
                    Worker *w = &g_workers[idx % g_num_workers];
                    pthread_mutex_lock(&w->q_mu);
                    if (w->pending_count == w->pending_cap) {
                        size_t ncap = w->pending_cap ? w->pending_cap * 2 : 64;
                        w->pending_ids = realloc(w->pending_ids, ncap * sizeof(int));
                        w->pending_cap = ncap;
                    }
                    w->pending_ids[w->pending_count++] = idx;
                    pthread_mutex_unlock(&w->q_mu);
                }
                for (int wi = 0; wi < g_num_workers; wi++) {
                    uint8_t b = 1;
                    ssize_t ign = write(g_workers[wi].pipe_w, &b, 1);
                    (void)ign;
                }
                if (delay_ms > 0 && off + batch < count) {
                    usleep((useconds_t)delay_ms * 1000U);
                }
            }
            uint64_t deadline = now_ms() + (uint64_t)timeout_ms;
            while (now_ms() < deadline) {
                int done = atomic_load(&g_alive_spawned) + atomic_load(&g_closed);
                if (done >= target_total) break;
                usleep(25000);
            }
            printf("ADDED %d %d %d %d %d %d %d\n",
                atomic_load(&g_alive_spawned),
                atomic_load(&g_connected),
                atomic_load(&g_closed),
                atomic_load(&g_disc_login),
                atomic_load(&g_disc_config),
                atomic_load(&g_disc_play),
                atomic_load(&g_disc_io));
            fflush(stdout);
        } else if (!strncmp(line, "MODE ", 5)) {
            char sub[32] = {0};
            double a = 0.0, bval = 0.0, cval = 0.0, dval = 0.0, eval_v = 0.0;
            int nargs = sscanf(line + 5, "%31s %lf %lf %lf %lf %lf", sub, &a, &bval, &cval, &dval, &eval_v);
            if (nargs >= 1 && !strcmp(sub, "orbit")) {
                atomic_store_explicit(&g_move_mode, MOVE_ORBIT, memory_order_relaxed);
                printf("OK MODE orbit\n");
            } else if (nargs >= 2 && !strcmp(sub, "walk")) {
                double rad = (a > 0.5) ? a : 64.0;
                double spd = (nargs >= 3 && bval > 0.05) ? bval : 4.3;
                atomic_store_explicit(&g_walk_radius_mm, (int)(rad * 1000.0), memory_order_relaxed);
                atomic_store_explicit(&g_walk_speed_mmps, (int)(spd * 1000.0), memory_order_relaxed);
                atomic_store_explicit(&g_move_mode, MOVE_WALK, memory_order_relaxed);
                printf("OK MODE walk %.2f %.2f\n", rad, spd);
            } else if (nargs >= 2 && !strcmp(sub, "vanilla_walk")) {
                double rad = (a > 0.5) ? a : 28.0;
                atomic_store_explicit(&g_walk_radius_mm, (int)(rad * 1000.0), memory_order_relaxed);
                atomic_store_explicit(&g_move_mode, MOVE_VANILLA_WALK, memory_order_relaxed);
                printf("OK MODE vanilla_walk %.2f\n", rad);
            } else if (nargs >= 2 && !strcmp(sub, "stream")) {
                double spd = (a > 0.5) ? a : 24.0;
                double spr = (nargs >= 3 && bval > 16.0) ? bval : 4096.0;
                atomic_store_explicit(&g_stream_speed_mmps, (int)(spd * 1000.0), memory_order_relaxed);
                atomic_store_explicit(&g_stream_spread_mm, (int)(spr * 1000.0), memory_order_relaxed);
                atomic_store_explicit(&g_move_mode, MOVE_STREAM, memory_order_relaxed);
                printf("OK MODE stream %.2f %.2f\n", spd, spr);
            } else if (nargs >= 1 && !strcmp(sub, "survival")) {
                int exp_pct = (nargs >= 2 && a >= 0.0 && a <= 100.0) ? (int)a : 15;
                double churn_pct = (nargs >= 3 && bval >= 0.0) ? bval : 15.0;
                double combat_hz = (nargs >= 4 && cval >= 0.0) ? cval : 1.0;
                double flight_bps = (nargs >= 5 && dval > 0.5) ? dval : 28.0;
                double skill_hz = (nargs >= 6 && eval_v >= 0.0) ? eval_v : 2.5;
                atomic_store_explicit(&g_survival_explorer_pct, exp_pct, memory_order_relaxed);
                atomic_store_explicit(&g_churn_pct_milli, (int)(churn_pct * 1000.0), memory_order_relaxed);
                atomic_store_explicit(&g_combat_mhz, (int)(combat_hz * 1000.0), memory_order_relaxed);
                atomic_store_explicit(&g_survival_flight_mmps, (int)(flight_bps * 1000.0), memory_order_relaxed);
                atomic_store_explicit(&g_survival_skill_mhz, (int)(skill_hz * 1000.0), memory_order_relaxed);
                atomic_store_explicit(&g_move_mode, MOVE_SURVIVAL, memory_order_relaxed);
                printf("OK MODE survival %d %.2f %.2f %.2f %.2f\n", exp_pct, churn_pct, combat_hz, flight_bps, skill_hz);
            } else if (nargs >= 2 && !strcmp(sub, "churn")) {
                double pct = (a >= 0.0) ? a : 0.0;
                atomic_store_explicit(&g_churn_pct_milli, (int)(pct * 1000.0), memory_order_relaxed);
                printf("OK MODE churn %.2f\n", pct);
            } else if (nargs >= 2 && !strcmp(sub, "actions")) {
                double hz = (a >= 0.0) ? a : 0.0;
                atomic_store_explicit(&g_actions_mhz, (int)(hz * 1000.0), memory_order_relaxed);
                printf("OK MODE actions %.2f\n", hz);
            } else if (nargs >= 2 && !strcmp(sub, "combat")) {
                double hz = (a >= 0.0) ? a : 0.0;
                double rad = (nargs >= 3 && bval > 0.5) ? bval : 8.0;
                atomic_store_explicit(&g_combat_mhz, (int)(hz * 1000.0), memory_order_relaxed);
                atomic_store_explicit(&g_combat_radius_mm, (int)(rad * 1000.0), memory_order_relaxed);
                printf("OK MODE combat %.2f %.2f\n", hz, rad);
            } else {
                printf("ERR MODE\n");
            }
            fflush(stdout);
        } else if (!strncmp(line, "RESET_RTT", 9)) {
            for (int wi = 0; wi < g_num_workers; wi++) {
                atomic_store_explicit(&g_workers[wi].rtt_samples, 0, memory_order_relaxed);
                for (int bi = 0; bi < RTT_HIST_BUCKETS; bi++) {
                    atomic_store_explicit(&g_workers[wi].rtt_hist[bi], 0, memory_order_relaxed);
                }
            }
            printf("OK RESET_RTT\n");
            fflush(stdout);
        } else if (!strncmp(line, "STATUS", 6)) {
            uint64_t rx_sum = 0, tx_sum = 0, rx_b = 0, tx_b = 0;
            uint64_t ch_sum = 0, sk_sum = 0, be_sum = 0, ca_sum = 0, rsp_sum = 0;
            uint64_t rtt_merged[RTT_HIST_BUCKETS] = {0};
            uint64_t rtt_total = 0;
            for (int wi = 0; wi < g_num_workers; wi++) {
                rx_sum += atomic_load_explicit(&g_workers[wi].rx_pkts, memory_order_relaxed);
                tx_sum += atomic_load_explicit(&g_workers[wi].tx_pkts, memory_order_relaxed);
                rx_b += atomic_load_explicit(&g_workers[wi].rx_bytes, memory_order_relaxed);
                tx_b += atomic_load_explicit(&g_workers[wi].tx_bytes, memory_order_relaxed);
                ch_sum += atomic_load_explicit(&g_workers[wi].chunks_rx, memory_order_relaxed);
                sk_sum += atomic_load_explicit(&g_workers[wi].persona_skills, memory_order_relaxed);
                be_sum += atomic_load_explicit(&g_workers[wi].block_edits, memory_order_relaxed);
                ca_sum += atomic_load_explicit(&g_workers[wi].combat_attacks, memory_order_relaxed);
                rsp_sum += atomic_load_explicit(&g_workers[wi].respawns, memory_order_relaxed);
                rtt_total += atomic_load_explicit(&g_workers[wi].rtt_samples, memory_order_relaxed);
                for (int bi = 0; bi < RTT_HIST_BUCKETS; bi++) {
                    rtt_merged[bi] += atomic_load_explicit(&g_workers[wi].rtt_hist[bi], memory_order_relaxed);
                }
            }
            double rtt_p50 = rtt_hist_percentile_ms(rtt_merged, rtt_total, 0.50);
            double rtt_p95 = rtt_hist_percentile_ms(rtt_merged, rtt_total, 0.95);
            double rtt_p99 = rtt_hist_percentile_ms(rtt_merged, rtt_total, 0.99);
            printf("STATUS %d %d %d %llu %llu %d %d %d %d %llu %llu %llu %.2f %.2f %.2f %llu %llu %llu %llu %llu %llu\n",
                atomic_load(&g_alive_spawned),
                atomic_load(&g_connected),
                atomic_load(&g_closed),
                (unsigned long long)rx_sum,
                (unsigned long long)tx_sum,
                atomic_load(&g_disc_login),
                atomic_load(&g_disc_config),
                atomic_load(&g_disc_play),
                atomic_load(&g_disc_io),
                (unsigned long long)rx_b,
                (unsigned long long)tx_b,
                (unsigned long long)atomic_load_explicit(&g_churn_cycles, memory_order_relaxed),
                rtt_p50,
                rtt_p95,
                rtt_p99,
                (unsigned long long)rtt_total,
                (unsigned long long)ch_sum,
                (unsigned long long)sk_sum,
                (unsigned long long)be_sum,
                (unsigned long long)ca_sum,
                (unsigned long long)rsp_sum);
            fflush(stdout);
        } else if (!strncmp(line, "CLOSE", 5)) {
            break;
        }
    }

    atomic_store(&g_stop, 1);
    for (int i = 0; i < g_num_workers; i++) {
        uint8_t b = 1;
        ssize_t ign = write(g_workers[i].pipe_w, &b, 1);
        (void)ign;
        pthread_join(g_workers[i].thread, NULL);
    }
    free(g_workers);
    printf("CLOSED\n");
    fflush(stdout);
    return 0;
}
