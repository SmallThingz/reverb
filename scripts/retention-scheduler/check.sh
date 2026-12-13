#!/bin/sh
# Host parity, full local history, JDK + Kotlin CLI and project Rust toolchain.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
base=aea3a95f6cf485118bfb65a18b1f6b993538760c
git show "$base:$j/RetentionMaintenanceScheduler.kt" | sed 's/^package app.smallthingz.reverb/package oracle/' > "$d/Oracle.kt"
"${KOTLINC:-kotlinc}" "$j/CapturePolicy.kt" "$j/RetentionMaintenanceScheduler.kt" "$d/Oracle.kt" \
    scripts/retention-scheduler/Compare.kt -d "$d/classes"
scripts/build-host-jni.sh "$d"
LD_LIBRARY_PATH="$d" "${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.CompareKt
