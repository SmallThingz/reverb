#!/usr/bin/env bash
# Build the production JNI libraries loaded by the app's host test JVM.
set -eu
components=$1
out=$2
cmake=$3
jdk=$4
toolchain=$5

case "$(uname -s)" in
    Linux) jni_platform=linux; core=libsmallthingz_native_ui.so; rpath='$ORIGIN'; identity="-Wl,-soname,$core" ;;
    Darwin) jni_platform=darwin; core=libsmallthingz_native_ui.dylib; rpath='@loader_path'; identity="-Wl,-install_name,@rpath/$core" ;;
    *) echo "The native inspection host build requires Linux or macOS." >&2; exit 1 ;;
esac

host=$(rustup run "$toolchain" rustc -vV | sed -n 's/^host: //p')
rustup run "$toolchain" cargo rustc --manifest-path "$components/Cargo.toml" \
    --locked --offline --release --lib --no-default-features --target "$host" \
    --target-dir "$out/cargo" -- "-Clink-arg=$identity"

mkdir -p "$out/lib"
"$cmake" -E copy_if_different "$out/cargo/$host/release/$core" "$out/lib/$core"
"$cmake" -S "$components/platform/android" -B "$out/cmake" -G Ninja \
    "-DCMAKE_MAKE_PROGRAM=$(dirname "$cmake")/ninja" -DCMAKE_BUILD_TYPE=Release \
    "-DSTUI_RUST_LIB=$out/lib/$core" "-DCMAKE_LIBRARY_OUTPUT_DIRECTORY=$out/lib" \
    "-DCMAKE_CXX_FLAGS=-I\"$jdk/include\" -I\"$jdk/include/$jni_platform\"" \
    -DCMAKE_BUILD_WITH_INSTALL_RPATH=ON "-DCMAKE_INSTALL_RPATH=$rpath"
"$cmake" --build "$out/cmake" --target smallthingz_inspection_jni
JAVA_HOME="$jdk" rustup run "$toolchain" bash "$(dirname "$0")/build-host-range-playhead.sh" \
    "$out/range-cargo" "$out/lib"
