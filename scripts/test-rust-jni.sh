#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
scripts/build-host-jni.sh "$d"
j=app/src/main/java/app/smallthingz/reverb
"${KOTLINC:-kotlinc}" "$j/LibraryRouter.kt" "$j/ShuttlePcmNative.kt" "$j/PcmConversionAdmission.kt" \
    "$j/PcmRateConverter.kt" app/src/reference/java/app/smallthingz/reverb/ScalarPcmRateConverter.kt \
    scripts/CheckRustJni.kt -d "$d/classes"
LD_LIBRARY_PATH="$d" "${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.CheckRustJniKt
