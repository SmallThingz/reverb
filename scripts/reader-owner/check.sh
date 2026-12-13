#!/usr/bin/env bash
# Deterministic host queues; no wall time, Android scheduling or power inference.
set -euo pipefail
cd "$(dirname "$0")/../.."
src=app/src/main/java/app/smallthingz/reverb
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
scripts/build-host-jni.sh "$out"
export LD_LIBRARY_PATH="$out${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
if [[ -n ${BASELINE:-} ]]; then
    git show "$BASELINE:$src/CaptureIoCoordinator.kt" > "$out/CaptureIoCoordinator.kt"
else
    cp "$src/CaptureIoCoordinator.kt" "$out/"
fi
sed -e 's/fun canScheduleRead(): Boolean = /fun canScheduleRead(): Boolean = counted() \&\& /' \
    -e 's/fun claimReadKick(pending: Boolean): Boolean = /fun claimReadKick(pending: Boolean): Boolean = counted() \&\& /' "$src/CapturePcmRing.kt" > "$out/CapturePcmRing.kt"
echo 'package android.media; object AudioRecord { const val READ_BLOCKING = 0 }' > "$out/Media.kt"
echo 'package android.util; object Log { fun e(tag:String,msg:String,t:Throwable): Nothing = throw t }' > "$out/Log.kt"
"${KOTLINC:-kotlinc}" "$src"/{CaptureReadIdentity,CaptureControlMailbox}.kt "$out"/*.kt scripts/reader-owner/*.kt -d "$out/classes"
"${KOTLIN:-kotlin}" -cp "$out/classes" app.smallthingz.reverb.ProbeKt
