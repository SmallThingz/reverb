#!/bin/sh
# Build the real Rust kernels for JVM tests, not an Android package.
set -eu
cd "$(dirname "$0")/.."
: "${JAVA_HOME:?set JAVA_HOME to a JDK}"
out=${1:?supply an output directory}
mkdir -p "$out"
export RUSTUP_AUTO_INSTALL=0
# The debug parity oracle needs the complete JNI dependency graph, with checked
# arithmetic and unwinding disabled at the native boundary.
case ${2:-release} in
    release) profile=release; set -- --release ;;
    debug) profile=debug; set -- -Zbuild-std=core
        export CARGO_PROFILE_DEV_PANIC=abort CARGO_PROFILE_DEV_OPT_LEVEL=0
        export CARGO_PROFILE_DEV_DEBUG_ASSERTIONS=true CARGO_PROFILE_DEV_OVERFLOW_CHECKS=true ;;
    *) echo "Unknown JNI build profile: $2" >&2; exit 2 ;;
esac
rustup run nightly-2025-09-18 cargo build --manifest-path app/src/main/rust/Cargo.toml \
    --target-dir "$out/cargo" --frozen "$@"
src=app/src/main/cpp
set --
while IFS= read -r symbol; do
    set -- "$@" "-Wl,-u,$symbol"
done <"$src/jni_rust_symbols"
"${CC:-cc}" -std=c11 -D_GNU_SOURCE -Os -Wall -Wextra -Werror -fPIC -shared -fno-fast-math -ffp-contract=off \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    -include "$src/jni_layout.h" \
    "$src/ndk_abi_checks.c" \
    "$out/cargo/$profile/libreverb_shuttle.a" \
    -Wl,--no-undefined -Wl,--version-script="$src/jni_exports.map" \
    "$@" -lm -o "$out/libreverb_file_move.so"
