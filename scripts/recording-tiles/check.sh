#!/bin/sh
# Linux/JDK and local git history. Optional JUNIT_CP contains JUnit 4 + Hamcrest.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
t=app/src/test/java/app/smallthingz/reverb
base=0c5410d641895fce58d8ac95c9c46a3df914dfdd
git show "$base:$j/RecordingTileService.kt" >"$d/original"
{
    echo 'package app.smallthingz.reverb'
    echo 'import java.util.EnumMap'
    echo 'import java.util.concurrent.atomic.AtomicBoolean'
    echo 'object ReverbService {'
    sed -n '/^    enum class BufferSlot(/,/^    }/p' "$j/ReverbService.kt"
    echo '}'
    sed -n '/^internal data class RecordingTileSnapshot(/,/^internal data class OneShotFullPreferenceRollbackToken(/{ /^internal data class OneShotFullPreferenceRollbackToken(/!p; }
        /^internal fun recordingTileRefreshTask(/,/^    fun snapshotOneShotFullPreferenceRollback(/{ /^    fun snapshotOneShotFullPreferenceRollback(/!p; }
        /^    fun markServiceStopped(/,/^    fun persistCurrentDurations(/{ /^    fun persistCurrentDurations(/!p; }
        /^    private fun persistOwnedDurations(/,/^internal fun readRecordingTileSnapshotNonBlocking(/{ /^internal fun readRecordingTileSnapshotNonBlocking(/!p; }' "$j/RecordingTileService.kt"
} >"$d/Host.kt"
{
    echo 'package oracle'
    echo 'import app.smallthingz.reverb.ReverbService'
    echo 'import app.smallthingz.reverb.RecordingTileSnapshot'
    sed -n '/^internal enum class RecordingTileCaptureState/,/^internal fun stoppedRecordingTileSnapshot(/{ /^internal fun stoppedRecordingTileSnapshot(/!p; }
        /^internal fun recordingTileSnapshotMayPublish(/,/^internal enum class RecordingTilePresence/{ /^internal enum class RecordingTilePresence/!p; }' "$d/original"
} >"$d/Oracle.kt"
set -- "$j/CapturePolicy.kt" "$d/Host.kt" "$d/Oracle.kt" scripts/recording-tiles/Compare.kt scripts/recording-tiles/CacheTrace.kt
if [ -n "${JUNIT_CP:-}" ]; then
    set -- "$@" -classpath "$JUNIT_CP" "$t/RecordingTileCaptureTransitionTest.kt" \
        "$t/TileCacheAuthorityTest.kt" "$t/RecordingTileDeliveryTest.kt" "$t/RecordingTileDurationPersistenceTest.kt"
fi
"${KOTLINC:-kotlinc}" "$@" -d "$d/classes"
scripts/build-host-jni.sh "$d"
export LD_LIBRARY_PATH="$d"
"${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.CompareKt
if [ -n "${JUNIT_CP:-}" ]; then
    "${KOTLIN:-kotlin}" -classpath "$d/classes:$JUNIT_CP" org.junit.runner.JUnitCore \
        app.smallthingz.reverb.TileCacheAuthorityTest app.smallthingz.reverb.RecordingTileCaptureTransitionTest app.smallthingz.reverb.RecordingTileDeliveryTest \
        app.smallthingz.reverb.RecordingTileDurationPersistenceTest
fi
