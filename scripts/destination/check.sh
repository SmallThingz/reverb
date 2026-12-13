#!/bin/sh
# Linux/JDK, full git history. Exercise Android-free service methods through production JNI.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
base=7f07c1c307ba9aaae28d14fd78a9892b7683f325
{
    echo 'package app.smallthingz.reverb'
    echo 'object ReverbService {'
    sed -n '/^    enum class BufferSlot(/,/^    }/p' "$j/ReverbService.kt"
    echo '}'
    sed -n '/^internal enum class CaptureBlobTapAction {/,/^}/p' "$j/CapturePresentation.kt"
    {
        git show "$base:$j/ReverbService.kt" | sed -n '/^internal fun canActivateCaptureBuffer(/,/^internal fun captureInputConfigurationChanged(/{ /^internal fun captureInputConfigurationChanged(/!p; }'
        git show "$base:$j/CapturePresentation.kt" | sed -n '/^internal fun captureBlobTapAction(/,/^}/p'
    } | sed 's/canActivateCaptureBuffer/oracleActivate/g;s/resolveAvailableCaptureBufferSlot/oracleAvailable/g;s/resolveCaptureBufferSlot/oracleResolve/g;s/defaultStartupBufferSlot/oracleDefault/g;s/captureBlobTapAction/oracleTap/g'
    sed -n '/^internal fun canActivateCaptureBuffer(/,/^internal fun captureInputConfigurationChanged(/{ /^internal fun captureInputConfigurationChanged(/!p; }' "$j/ReverbService.kt"
    sed -n '/^internal fun captureBlobTapAction(/,/^internal fun oppositeBufferSlot(/{ /^internal fun oppositeBufferSlot(/!p; }' "$j/CapturePresentation.kt"
    cat scripts/destination/Compare.kt.in
} > "$d/Compare.kt"
"${KOTLINC:-kotlinc}" "$j/CapturePolicy.kt" "$d/Compare.kt" -d "$d/classes"
scripts/build-host-jni.sh "$d"
LD_LIBRARY_PATH="$d" "${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.CompareKt
