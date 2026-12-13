#!/bin/sh
# Compare the original C ABI and direct Rust JNI exports from pinned source.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
baseline=a774f8f8acc93cb32828846c8df8183aea2ddded
mkdir "$d/base"
git archive "$baseline" app/src/main/cpp app/src/main/rust ui/reverb-ui scripts/build-host-jni.sh |
    tar -x -C "$d/base"
"$d/base/scripts/build-host-jni.sh" "$d/old"
scripts/build-host-jni.sh "$d/new"
"${KOTLINC:-kotlinc}" "$j/LibraryRouter.kt" scripts/native-ui-jni/Compare.kt -d "$d/classes"
for path in old new; do
    LD_LIBRARY_PATH="$d/$path" "${KOTLIN:-kotlin}" -classpath "$d/classes"         app.smallthingz.reverb.CompareKt "$d/$path.bin"
done
cmp "$d/old.bin" "$d/new.bin"
