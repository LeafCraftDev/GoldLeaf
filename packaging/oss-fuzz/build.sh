#!/bin/bash -eu
# Google OSS-Fuzz build script for GoldLeaf native C11 SIMD/.lca/wire/ring kernels.

NATIVE_DIR="$SRC/goldleaf/folia-server/native"
FUZZ_DIR="$NATIVE_DIR/fuzz"
BUILD_DIR="$WORK/goldleaf-native-objs"
mkdir -p "$BUILD_DIR"

COMMON_FLAGS="-std=c11 -ffp-contract=off -Wall -Wextra -Werror $CFLAGS -I$NATIVE_DIR"

$CC $COMMON_FLAGS -c "$NATIVE_DIR/goldleaf_native_core.c" -o "$BUILD_DIR/core.o"
$CC $COMMON_FLAGS -c "$NATIVE_DIR/goldleaf_compute_ring.c" -o "$BUILD_DIR/ring.o"

OBJS=("$BUILD_DIR/core.o" "$BUILD_DIR/ring.o")
ARCH="$(uname -m)"
if [[ "$ARCH" == "x86_64" ]]; then
  $CC $COMMON_FLAGS -mavx2 -mbmi2 -mfma -c "$NATIVE_DIR/goldleaf_native_avx2.c" -o "$BUILD_DIR/avx2.o"
  $CC $COMMON_FLAGS -mavx512f -mavx512bw -mavx512dq -mavx512vl -mavx512cd -mbmi2 -mfma \
    -c "$NATIVE_DIR/goldleaf_native_avx512.c" -o "$BUILD_DIR/avx512.o"
  OBJS+=("$BUILD_DIR/avx2.o" "$BUILD_DIR/avx512.o")
elif [[ "$ARCH" == "aarch64" ]]; then
  $CC $COMMON_FLAGS -c "$NATIVE_DIR/goldleaf_native_neon.c" -o "$BUILD_DIR/neon.o"
  OBJS+=("$BUILD_DIR/neon.o")
fi

for target in fuzz_lca_codec fuzz_wire_and_antixray fuzz_compute_ring; do
  $CC $COMMON_FLAGS \
    "$FUZZ_DIR/${target}.c" \
    "${OBJS[@]}" \
    $LIB_FUZZING_ENGINE \
    -lpthread -ldl -lm \
    -o "$OUT/${target}"
done
