#!/bin/sh
# Same Kotlin fixtures and production JNI adapter, using the Android Cargo release profile.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
scripts/build-host-jni.sh "$d"
"${KOTLINC:-kotlinc}" "app/src/test/java/app/smallthingz/reverb/AudioVisualizationAnalyzer.kt" "$j/RustVisualization.kt" \
    scripts/visualization/Oracle.kt -d "$d/classes"
for path in kotlin jni; do
    LD_LIBRARY_PATH="$d" "${KOTLIN:-kotlin}" -classpath "$d/classes" \
        app.smallthingz.reverb.OracleKt "$d/$path.bin" "$path" > "$d/$path.log"
    sed "s/kotlin_ns/${path}_ns/" "$d/$path.log"
done
cmp "$d/kotlin.bin" "$d/jni.bin"
test "$(tail -1 "$d/kotlin.log")" = "$(tail -1 "$d/jni.log")"
