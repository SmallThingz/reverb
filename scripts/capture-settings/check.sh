#!/bin/sh
# Linux/JDK, full history. Compile the real service apply method twice against trace-only OS seams.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
base=6c592415f70bb91270c83962881610804c3e5d9e
for file in ReverbService CaptureSettingsInputAdmission SettingsRuntimeLifetime PersistentAudioChunkStore; do
    git show "$base:$j/$file.kt" >"$d/$file"
done
helpers() {
    sed -n '/^internal fun serviceHasHealthyListeningLifetime(/,/^$/p;
        /^internal fun serviceHasPendingCaptureInitializationLifetime(/,/^$/p;
        /^internal fun shouldAttemptAutomaticListeningStart(/,/^$/p;
        /^internal fun shouldEnsureRuntimeCaptureAfterInitialization(/,/^$/p;
        /^internal fun shouldRetrySuspendedListeningWithForegroundUi(/,/^$/p;
        /^internal fun captureInputConfigurationChanged(/,/^$/p' "$1"
}
oracle() {
    sed 's/captureInputConfigurationChanged/oracleChanged/g;s/captureSettingsMayResumeLoopingInput/oracleResume/g;
        s/serviceHasHealthyListeningLifetime/oracleHealthy/g;s/serviceHasPendingCaptureInitializationLifetime/oraclePending/g;
        s/shouldAttemptAutomaticListeningStart/oracleAuto/g;s/shouldEnsureRuntimeCaptureAfterInitialization/oracleEnsure/g;
        s/shouldRetrySuspendedListeningWithForegroundUi/oracleRetry/g;s/settingsRuntimeKeepaliveShouldBeSticky/oracleSticky/g;
        s/applyConfiguredPreferencesOnAudioThread/applyBaseline/g'
}
{
    echo 'package app.smallthingz.reverb'
    echo 'object ReverbService {'
    grep 'const val STATE_LISTENING =' "$j/ReverbService.kt"
    sed -n '/^    data class RecorderConfigurationSnapshot(/,/^    )$/p' "$j/ReverbService.kt"
    echo '}'
    sed -n '/^internal data class RetentionConfiguration(/,/^)/p' "$j/RetentionRecovery.kt"
    sed -n '/^internal fun normalizeRetentionValue(/,/^}/p' "$d/PersistentAudioChunkStore"
    helpers "$j/ReverbService.kt"
    helpers "$d/ReverbService" | oracle
    sed -n '/^internal fun captureSettingsMayResumeLoopingInput(/,/^}/p' "$d/CaptureSettingsInputAdmission" | oracle
    sed -n '/^internal fun settingsRuntimeKeepaliveShouldBeSticky(/,$p' "$d/SettingsRuntimeLifetime" | oracle
    cat scripts/capture-settings/Seams.kt.in
    sed -n '/^    private fun applyConfiguredPreferencesOnAudioThread(/,/^    }/p' "$d/ReverbService" | oracle
    sed -n '/^    private fun applyConfiguredPreferencesOnAudioThread(/,/^    }/p' "$j/ReverbService.kt"
    echo '}'
} > "$d/Host.kt"
"${KOTLINC:-kotlinc}" "$j/CapturePolicy.kt" "$j/CaptureSettingsInputAdmission.kt" "$j/SettingsRuntimeLifetime.kt" \
    "$d/Host.kt" scripts/capture-settings/Compare.kt -d "$d/classes"
scripts/build-host-jni.sh "$d"
LD_LIBRARY_PATH="$d" "${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.CompareKt
