#!/bin/sh
# Compare actual enqueue sites in Kotlin with fake clocks, handlers and an executor.
set -eu
cd "$(dirname "$0")/../.."
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
j=app/src/main/java/app/smallthingz/reverb
git show "430e6f86b2026627936740f749a69d9a57fd76ab:$j/ReverbService.kt" >"$d/before"
{
  echo 'package app.smallthingz.reverb'
  echo 'import java.util.concurrent.RejectedExecutionException'
  sed -n '/^internal class RetentionReleaseHint(/,$p' "$j/RetentionMaintenanceScheduler.kt"
  for kind in Before After; do
    if [ "$kind" = Before ]; then src=$d/before; else src=$j/ReverbService.kt; fi
    echo "internal class $kind : Fixture() {"
    sed -n '/private val durabilitySyncTask = Runnable {/,/^    }$/p;
      /private val retryRetentionMaintenance = Runnable/p;
      /private fun requestDurabilitySyncIfDue(/,/^    }$/p;
      /const val ACTIVE_PAYLOAD_SYNC_INTERVAL_NANOS =/p;
      /const val RETENTION_MAINTENANCE_BLOCKED_RETRY_MILLIS =/p' "$src" |
        sed 's/const val/val/g; s/private fun requestDurabilitySyncIfDue(nowNanos: Long = System.nanoTime())/override fun requestDurabilitySyncIfDue(nowNanos: Long)/'
    sed -n '/val releaseHint = RetentionReleaseHint/p' "$src"
    sed -n 's/.*onMaintenanceNeeded = \(.*\),$/    override val hint: () -> Unit = \1/p' "$src" | head -1
    echo 'override fun retry() {'
    if [ "$kind" = Before ]; then
      sed -n '/if (completion == RetentionPassCompletion.WAIT_FOR_LEASE)/,/^            } else {/p' "$src" | sed '1,3d;$d'
    else
      sed -n '/mainHandler.postDelayed(retryRetentionMaintenance,/p' "$src"
    fi
    echo '}'
    echo '}'
  done
} >"$d/Handler.kt"
"${KOTLINC:-kotlinc}" "$j/CapturePolicy.kt" "$d/Handler.kt" scripts/retention-scheduler/Wakes.kt -d "$d/classes"
scripts/build-host-jni.sh "$d"
LD_LIBRARY_PATH="$d" "${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.WakesKt
