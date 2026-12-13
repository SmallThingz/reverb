#!/bin/sh
# Build the real Rust kernels for JVM tests, not an Android package.
set -eu
cd "$(dirname "$0")/.."
: "${JAVA_HOME:?set JAVA_HOME to a JDK}"
out=${1:?supply an output directory}
mkdir -p "$out"
export RUSTUP_AUTO_INSTALL=0
rustup run nightly-2025-09-18 cargo build --manifest-path app/src/main/rust/Cargo.toml \
    --target-dir "$out/cargo" --frozen --release
src=app/src/main/cpp
"${CC:-cc}" -std=c11 -Os -Wall -Wextra -Werror -fPIC -shared -fno-fast-math -ffp-contract=off \
    "$src/silence.c" \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" "$src/visualization.c" \
    -include "$src/jni_layout.h" \
    "$src/pcm.c" \
    "$src/capture_policy.c" \
    "$src/capture_writer.c" \
    "$src/shuttle_pcm.c" "$src/library_route.c" "$out/cargo/release/libreverb_shuttle.a" \
    -Wl,--no-undefined -Wl,--version-script="$src/jni_exports.map" \
    -Wl,-u,Java_app_smallthingz_reverb_WavHeader_encode \
    -Wl,-u,Java_app_smallthingz_reverb_WavReader_scan -lm -o "$out/libreverb_file_move.so"
