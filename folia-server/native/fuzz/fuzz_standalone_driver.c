/*
 * Standalone deterministic PRNG + corpus driver for environments without libFuzzer
 * (e.g., GCC-only Linux hosts or minimal CI containers).
 *
 * When compiling with Clang libFuzzer (`-fsanitize=fuzzer,address,undefined`), do NOT link
 * this file — libFuzzer provides its own main() calling LLVMFuzzerTestOneInput().
 */

#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

extern int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size);

static uint64_t splitmix64(uint64_t* state) {
    uint64_t z = (*state += 0x9E3779B97F4A7C15ULL);
    z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ULL;
    z = (z ^ (z >> 27)) * 0x94D049BB133111EBULL;
    return z ^ (z >> 31);
}

int main(int argc, char** argv) {
    unsigned long iterations = 10000UL;
    if (argc >= 2) {
        char* endptr = NULL;
        unsigned long parsed = strtoul(argv[1], &endptr, 10);
        if (endptr != argv[1] && parsed > 0UL) {
            iterations = parsed;
        }
    }

    uint8_t buf[4096];
    uint64_t rng = 0x601D1EAF26300001ULL;

    /* Run edge-case empty/tiny inputs first */
    (void)LLVMFuzzerTestOneInput(buf, 0u);
    for (size_t sz = 1u; sz <= 32u; sz++) {
        for (size_t i = 0u; i < sz; i++) {
            buf[i] = (uint8_t)(splitmix64(&rng) & 0xFFu);
        }
        (void)LLVMFuzzerTestOneInput(buf, sz);
    }

    for (unsigned long it = 0UL; it < iterations; it++) {
        const size_t sz = (size_t)(splitmix64(&rng) % sizeof(buf));
        for (size_t i = 0u; i < sz; i++) {
            buf[i] = (uint8_t)(splitmix64(&rng) & 0xFFu);
        }
        (void)LLVMFuzzerTestOneInput(buf, sz);
    }

    printf("PASS standalone fuzz smoke (%lu iterations)\n", iterations);
    return 0;
}
