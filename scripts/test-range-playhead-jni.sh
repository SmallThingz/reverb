#!/usr/bin/env bash
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
trap 'rm -r -- "$work"' EXIT
: "${JAVA_HOME:?Set JAVA_HOME to a Linux JDK with JNI headers}"
: "${ANDROIDX_ANNOTATION_JAR:?Set ANDROIDX_ANNOTATION_JAR to the AndroidX annotation JVM jar}"
cargo build --offline --locked --release --target-dir "$work/cargo" \
    --manifest-path "$root/app/src/main/rust/range-playhead/Cargo.toml"
"${CC:-cc}" -std=c11 -O2 -fPIC -shared -fvisibility=hidden -Wall -Wextra -Werror \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" "$root/app/src/main/cpp/reverb_range_playhead_jni.c" \
    "$work/cargo/release/libreverb_range_playhead.a" -Wl,--exclude-libs,ALL,--no-undefined \
    -ldl -lpthread -lm -o "$work/libreverb_range_playhead_jni.so"
"${KOTLINC:-kotlinc}" -classpath "$ANDROIDX_ANNOTATION_JAR" -d "$work/test.jar" \
    "$root/native-ui/src/main/kotlin/smallthingz/ui/common/RecordingPlaybackClock.kt" \
    "$root/app/src/main/java/app/smallthingz/reverb/nativeui/RustRangePlayhead.kt" \
    "$root/app/src/test/range-playhead/RangePlayheadJniTest.kt"
compiler=$(command -v "${KOTLINC:-kotlinc}")
stdlib=${KOTLIN_STDLIB_JAR:-$(dirname "$(readlink -f "$compiler")")/../lib/kotlin-stdlib.jar}
"$JAVA_HOME/bin/java" -Xcheck:jni -Djava.library.path="$work" -cp "$work/test.jar:$stdlib" \
    app.smallthingz.reverb.nativeui.RangePlayheadJniTestKt
