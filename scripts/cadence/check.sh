#!/bin/sh
# Linux/JDK, full history. Check the actual legacy methods, not a second app implementation.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
base=7f07c1c307ba9aaae28d14fd78a9892b7683f325
git show "$base:$j/ReverbService.kt" >"$d/service"
git show "$base:$j/RecorderPreferences.kt" >"$d/prefs"
{
    echo 'package app.smallthingz.reverb'
    # Keep the retired JVM cache as a historical microbenchmark control only.
    git show "0c39431276eb775741336909ff589a27e7c5af92:$j/CapturePolicy.kt" |
        sed -n '/^internal class CaptureCadence(/,/^}/p'
    echo 'enum class ExportFormat { WAV, FLAC }'
    echo 'enum class ExportCodec { PCM_16, OTHER }'
    echo 'object ReverbService {'
    grep 'const val .*CAPTURE_READ_TARGET_MILLIS' "$d/service"
    echo '}'
    sed -n '/^internal fun captureReadByteCount(/,/^}/p' "$d/service" | sed s/captureReadByteCount/oracleRead/
    sed -n '/^fun orderSampleRatesByPreference(/,/^}/p; /^internal fun isExportConfigurationSupported(/,/^}/p' "$d/prefs" |
        sed 's/orderSampleRatesByPreference/oracleOrder/;s/isExportConfigurationSupported/oracleSupports/'
    sed -n '/^fun orderSampleRatesByPreference(/,/^}/p; /^internal fun isExportConfigurationSupported(/,/^}/p' "$j/RecorderPreferences.kt"
} >"$d/Host.kt"
"${KOTLINC:-kotlinc}" "$j/CapturePolicy.kt" "$d/Host.kt" scripts/cadence/Compare.kt -d "$d/classes"
scripts/build-host-jni.sh "$d"
LD_LIBRARY_PATH="$d" "${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.CompareKt
