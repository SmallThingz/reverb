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
set --
while IFS= read -r symbol; do
    set -- "$@" "-Wl,-u,$symbol"
done <"$src/jni_rust_symbols"
"${CC:-cc}" -std=c11 -D_GNU_SOURCE -Os -Wall -Wextra -Werror -fPIC -shared -fno-fast-math -ffp-contract=off \
    "$src/silence.c" \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    -include "$src/jni_layout.h" \
    "$src/no_replace_file_move.c" \
    "$src/pcm.c" \
    "$src/capture_policy.c" \
    "$src/capture_writer.c" \
    "$src/shuttle_pcm.c" "$out/cargo/release/libreverb_shuttle.a" \
    -Wl,--no-undefined -Wl,--version-script="$src/jni_exports.map" \
    "$@" -lm -o "$out/libreverb_file_move.so"
