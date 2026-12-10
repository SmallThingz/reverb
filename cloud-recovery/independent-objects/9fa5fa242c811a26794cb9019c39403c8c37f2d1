#!/usr/bin/env bash
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cargo_dir=$1
libs=$2
: "${JAVA_HOME:?Set JAVA_HOME to a JDK with JNI headers}"

case "$(uname -s)" in
    Linux)
        platform=linux
        library=libreverb_range_playhead_jni.so
        flags=(-shared -Wl,--exclude-libs,ALL,--no-undefined -ldl -lpthread -lm)
        ;;
    Darwin)
        platform=darwin
        library=libreverb_range_playhead_jni.dylib
        flags=(-dynamiclib -Wl,-dead_strip -liconv)
        ;;
    *) echo "The range playhead host build requires Linux or macOS." >&2; exit 1 ;;
esac

host=$(rustc -vV | sed -n 's/^host: //p')
cargo build --offline --locked --release --target "$host" --target-dir "$cargo_dir" \
    --manifest-path "$root/app/src/main/rust/range-playhead/Cargo.toml"
mkdir -p "$libs"
"${CC:-cc}" -std=c11 -O2 -fPIC -fvisibility=hidden -Wall -Wextra -Werror \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/$platform" "$root/app/src/main/cpp/reverb_range_playhead_jni.c" \
    "$cargo_dir/$host/release/libreverb_range_playhead.a" "${flags[@]}" -o "$libs/$library"
