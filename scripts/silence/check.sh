#!/bin/sh
# Linux host. Use the real pre-migration source from local history; no duplicate runtime.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
export RUSTUP_AUTO_INSTALL=0
j=app/src/main/java/app/smallthingz/reverb
git show "142bae7419055ffc219f0336822dc866c1435549:$j/SilenceGate.kt" >"$d/base.kt"
sed -n '1,/^internal const val SILENCE_MIN_HZ/{ /^internal const val SILENCE_MIN_HZ/!p; }
    /^internal const val SILENCE_HOLD_MILLIS/p
    /^private val silenceCurveFrequencies/p
    /^internal fun sampledSilenceCurve(/,/^}/p
    /^internal class SilenceSpectrum(/,/^}/p
    /^private const val SILENCE_CONTINUATION_/p
    /^internal class SilenceGateStream(/,/^}/p' "$d/base.kt" |
    sed 's/SilenceSpectrum/OracleSpectrum/g;s/SilenceGateStream/OracleStream/g;s/sampledSilenceCurve/oracleSampledSilenceCurve/g' >"$d/Oracle.kt"
{
    echo 'package app.smallthingz.reverb'
    sed -n '/internal data class CapturePcmBudget(/,/^}/p' "$j/CapturePcmRing.kt"
    sed -n '/internal fun recordingTimestampWithOffset(/,/^}/p' "$j/RecordingTrim.kt"
} >"$d/Host.kt"
"${KOTLINC:-kotlinc}" "$d/Host.kt" "$j/SilenceGate.kt" scripts/silence/Compare.kt "$d/Oracle.kt" -d "$d/classes"
# Unoptimized debug kernel with overflow and bounds checks, same production JNI.
src=$PWD/app/src/main/rust
printf '#[path="%s/jni.rs"] mod jni;\n#[path="%s/silence.rs"] mod silence;\n' "$src" "$src" >"$d/debug.rs"
printf '#[path="%s/capture_ring_jni.rs"] mod capture_ring_jni;\n' "$src" >>"$d/debug.rs"
printf '#[path="%s/capture_mailbox.rs"] mod capture_mailbox;\n' "$src" >>"$d/debug.rs"
rustup run nightly-2025-09-18 rustc --edition 2021 --crate-type cdylib -C panic=abort \
    -C debug-assertions=yes -C overflow-checks=yes "$d/debug.rs" -o "$d/libreverb_file_move.so"
LD_LIBRARY_PATH="$d" "${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.CompareKt debug "$@"
scripts/build-host-jni.sh "$d"
LD_LIBRARY_PATH="$d" "${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.CompareKt "$@"
