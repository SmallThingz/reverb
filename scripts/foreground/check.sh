#!/bin/sh
# Linux host, JDK, Kotlin CLI and local full history. Android effects are trace sinks.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
base=4cac62e3ef9d9cce619a7e34bbe0f32fccc71c99
git show "$base:$j/ReverbService.kt" >"$d/original"
git show "$base:$j/RetentionForegroundPublication.kt" |
    sed '/^internal data class ForegroundNotificationContent/d;s/RetentionForegroundPublication/LegacyPublication/g' >"$d/Legacy.kt"
extract() {
    echo 'package app.smallthingz.reverb'
    sed -n '/^internal fun retentionMaintenanceMayRun(/,/^internal fun captureCommandRollbackRequiresFailClosed(/{ /^internal fun captureCommandRollbackRequiresFailClosed(/!p; }' "$1"
    echo 'internal class ReverbService(bits: Int, failure: String) : Trace(bits, failure) {'
    echo '    val foregroundPublication = RetentionForegroundPublication(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)'
    sed -n '/^    private fun foregroundNotificationContent(/,/^    }/p;
        /^    private fun refreshCapturePolicyNotificationOnMain(/,/^    }/p;
        /^    private fun buildNotification(/,/^    }/p;
        /^    private fun promoteForeground(/,/^    }/p;
        /^    private fun stopForegroundTracked(/,/^    }/p' "$1"
    cat scripts/foreground/Run.kt.in
    echo '}'
}
extract "$j/ReverbService.kt" >"$d/Current.kt"
extract "$d/original" | sed 's/ReverbService/LegacyService/g;s/RetentionForegroundPublication/LegacyPublication/g;
    s/retentionMaintenanceMayRun/oldMaintenance/g;s/retentionMaintenanceHasProtectedLifetime/oldProtected/g;
    s/exportShouldRefreshDataSyncNotification/oldExport/g;s/clearShouldRefreshDataSyncNotification/oldClear/g;
    s/foregroundServiceTypesForWork/oldTypes/g' >"$d/Original.kt"
set -- "$j/CapturePolicy.kt" "$j/RetentionForegroundPublication.kt" "$d/Current.kt" "$d/Original.kt" "$d/Legacy.kt" scripts/foreground/Trace.kt
if [ -n "${JUNIT_CP:-}" ]; then
    t=app/src/test/java/app/smallthingz/reverb
    {
        echo 'package app.smallthingz.reverb'
        echo 'import org.junit.Assert.*'
        echo 'import org.junit.Test'
        echo 'class LifetimeTests {'
        sed -n '/^    fun retentionUsesDataSyncWhenMicrophoneDoesNotOwnLifetime(/,/^    fun staleKeepaliveCannotStopHealthyListeningLifetime(/{ /^    fun staleKeepaliveCannotStopHealthyListeningLifetime(/!p; }' "$t/ServiceForegroundLifetimeTest.kt" |
            sed '1i\    @Test
                $d'
        echo '}'
    } > "$d/LifetimeTests.kt"
    set -- "$@" -classpath "$JUNIT_CP" "$d/LifetimeTests.kt" "$t/RetentionForegroundPublicationTest.kt"
fi
"${KOTLINC:-kotlinc}" "$@" -d "$d/classes"
scripts/build-host-jni.sh "$d"
export LD_LIBRARY_PATH="$d"
"${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.TraceKt
if [ -n "${JUNIT_CP:-}" ]; then
    "${KOTLIN:-kotlin}" -classpath "$d/classes:$JUNIT_CP" org.junit.runner.JUnitCore \
        app.smallthingz.reverb.LifetimeTests app.smallthingz.reverb.RetentionForegroundPublicationTest
fi
