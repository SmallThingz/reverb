#!/bin/sh
# Differential host test of the Kotlin-to-Rust ABI, including in-place outputs.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
baseline=d5e9ce4e9b31dde7ad40e77c3492caf39608396f
mkdir "$d/base"
git archive "$baseline" app/src/main/cpp app/src/main/rust ui/reverb-ui scripts/build-host-jni.sh |
    tar -x -C "$d/base"
"$d/base/scripts/build-host-jni.sh" "$d/old"
scripts/build-host-jni.sh "$d/new"
"${KOTLINC:-kotlinc}" "$j/CaptureWriter.kt" scripts/capture-writer-jni/Compare.kt -d "$d/classes"
for path in old new; do
    LD_LIBRARY_PATH="$d/$path" "${KOTLIN:-kotlin}" -classpath "$d/classes" \
        app.smallthingz.reverb.CompareKt "$d/$path.bin"
done
cmp "$d/old.bin" "$d/new.bin"
