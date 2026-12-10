#!/usr/bin/env bash
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
trap 'rm -r -- "$work"' EXIT
: "${JAVA_HOME:?Set JAVA_HOME to a Linux JDK with JNI headers}"
: "${ANDROIDX_ANNOTATION_JAR:?Set ANDROIDX_ANNOTATION_JAR to the AndroidX annotation JVM jar}"
libs=${RANGE_PLAYHEAD_JNI_DIR:-$work}
if [[ -z ${RANGE_PLAYHEAD_JNI_DIR:-} ]]; then
    bash "$root/scripts/build-host-range-playhead.sh" "$work/cargo" "$libs"
fi
"${KOTLINC:-kotlinc}" -classpath "$ANDROIDX_ANNOTATION_JAR" -d "$work/test.jar" \
    "$root/native-ui/src/main/kotlin/smallthingz/ui/common/RecordingPlaybackClock.kt" \
    "$root/app/src/main/java/app/smallthingz/reverb/nativeui/RustRangePlayhead.kt" \
    "$root/app/src/test/range-playhead/RangePlayheadJniTest.kt"
compiler=$(command -v "${KOTLINC:-kotlinc}")
stdlib=${KOTLIN_STDLIB_JAR:-$(dirname "$(readlink -f "$compiler")")/../lib/kotlin-stdlib.jar}
"$JAVA_HOME/bin/java" -Xcheck:jni "-Djava.library.path=$libs" -cp "$work/test.jar:$stdlib" \
    app.smallthingz.reverb.nativeui.RangePlayheadJniTestKt
