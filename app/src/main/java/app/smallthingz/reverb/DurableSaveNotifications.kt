package app.smallthingz.reverb

import app.smallthingz.reverb.CapturePolicy.SaveNoticeEffect as Notice
import app.smallthingz.reverb.CapturePolicy.SaveNoticeMode
import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal const val DURABLE_SAVE_NOTIFICATION_ID = 44
private val DURABLE_SAVE_CHANNEL = ReverbNotificationChannel.SAVE_RESULTS.id
private const val DURABLE_SAVE_TAG_PREFIX = "reverb-save-job:"

/** A UUID remains the identity; equal numeric hashes can never replace another pending job. */
internal fun durableSaveNotificationTag(jobId: String): String = DURABLE_SAVE_TAG_PREFIX + jobId

internal object DurableSaveNotifications {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    @Synchronized
    fun start(context: Context, canRetireUnpresented: (String) -> Boolean) {
        if (started) return
        started = true
        val app = context.applicationContext
        scope.launch {
            val manager = app.getSystemService(NotificationManager::class.java) ?: return@launch
            val rendered = mutableMapOf<String, RenderedSaveNotification>()
            val retirements = SaveNotificationRetirements()
            val desired = LinkedHashMap<String, PendingSave>()
            val explicitlyFinished = LinkedHashSet<String>()
            combine(DurableSaveJobs.state, DurableSaveJobs.readiness) { jobs, readiness -> jobs to readiness }
                .collect { (jobs, readiness) ->
                    try {
                        CapturePolicy.saveNoticePass(SaveNoticeMode.REFRESH.ordinal, readiness.loaded) { op ->
                            when (Notice.entries[op]) {
                                Notice.ENSURE -> ReverbNotificationChannels.ensure(app, ReverbNotificationChannel.SAVE_RESULTS)
                                Notice.SELECT -> for (job in jobs) {
                                    if (durableSaveNeedsProgressNotification(job)) desired[job.id] = job
                                    else explicitlyFinished.add(job.id)
                                }
                                Notice.CANCEL_MISSING -> retirements.cancelMissing(explicitlyFinished, desired.keys, rendered.keys) { id ->
                                    manager.cancel(durableSaveNotificationTag(id), DURABLE_SAVE_NOTIFICATION_ID)
                                }
                                Notice.ORPHANS -> retireOrphans(manager, desired, canRetireUnpresented)
                                Notice.PRUNE_RENDERED -> rendered.keys.retainAll(desired.keys)
                                Notice.ALLOWED -> return@saveNoticePass notificationDeliveryAvailable(app, manager)
                                Notice.PUBLISH -> for (job in desired.values) {
                                    val previous = rendered[job.id]
                                    val view = renderedSaveNotification(job, previous)
                                    if (previous === view) continue
                                    manager.notify(durableSaveNotificationTag(job.id), DURABLE_SAVE_NOTIFICATION_ID,
                                        buildNotification(app, job, view))
                                    rendered[job.id] = view
                                }
                                Notice.RETIRE_LEGACY -> ReverbNotificationChannels.retireLegacySaveProgress(manager)
                                else -> error("Unexpected Save notification effect")
                            }
                            true
                        }
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        // Progress delivery is optional; the durable job and terminal feedback retain ownership.
                        Log.w("DurableSaveNotifications", "Unable to update save progress notification", error)
                    } finally {
                        // Keep only the capacity across ticks, even after permission denial or failure.
                        desired.clear()
                        explicitlyFinished.clear()
                    }
                }
        }
    }

    private fun retireOrphans(manager: NotificationManager, desired: Map<String, PendingSave>,
                              canRetireUnpresented: (String) -> Boolean) {
        // An authoritative scan can precede main-thread row adoption; confirm
        // ownership only for exact-tag orphans.
        for (active in manager.activeNotifications) {
            val tag = active.tag ?: continue
            if (active.id != DURABLE_SAVE_NOTIFICATION_ID || !tag.startsWith(DURABLE_SAVE_TAG_PREFIX)) continue
            val id = tag.removePrefix(DURABLE_SAVE_TAG_PREFIX)
            if (id !in desired && canRetireUnpresented(id)) manager.cancel(tag, DURABLE_SAVE_NOTIFICATION_ID)
        }
    }

    private fun notificationDeliveryAvailable(context: Context, manager: NotificationManager): Boolean =
        manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(DURABLE_SAVE_CHANNEL)?.importance?.let { it != NotificationManager.IMPORTANCE_NONE } == true &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    private fun buildNotification(context: Context, job: PendingSave, view: RenderedSaveNotification): Notification {
        val failed = job.presentation and SavePolicy.ALERT != 0
        val intent = Intent(context, MainActivity::class.java).apply {
            action = "${context.packageName}.SAVE_JOB.${job.id}"
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pendingIntent = PendingIntent.getActivity(context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val status = context.getString(when (job.phase) {
            SavePhase.QUEUED -> R.string.save_job_queued
            SavePhase.SAVING -> R.string.saving
            SavePhase.RECOVERING -> R.string.save_job_recovering
            SavePhase.FAILED -> R.string.save_job_failed
        })
        val detail = if (failed) safeReportedErrorDetail(job.error, 512) ?: status
            else view.percent?.let { context.getString(R.string.save_job_progress, job.displayName, it) }
                ?: job.displayName
        return NotificationCompat.Builder(context, DURABLE_SAVE_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification_recording)
            .setContentTitle(status)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (failed) "${job.displayName}\n$detail" else detail))
            .setContentIntent(pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(!failed)
            .setAutoCancel(failed)
            .apply { if (!failed) setProgress(100, view.percent ?: 0, view.percent == null) }
            .build()
    }
}

/** Collector-local cancel requests for completed jobs still retained by the Save presentation. */
internal class SaveNotificationRetirements {
    private val canceledCompleted = mutableSetOf<String>()

    fun cancelMissing(
        completed: Set<String>,
        desired: Set<String>,
        rendered: MutableSet<String>,
        cancel: (String) -> Unit,
    ) {
        canceledCompleted.retainAll(completed)
        for (id in completed) {
            if (id in canceledCompleted) continue
            cancel(id)
            // Keep both the retry and the rendered entry if the cancellation throws.
            canceledCompleted.add(id)
            rendered.remove(id)
        }
        val iterator = rendered.iterator()
        while (iterator.hasNext()) {
            val id = iterator.next()
            if (id in desired) continue
            cancel(id)
            iterator.remove()
        }
    }
}

/** One exact-ID observer entry. Raw bits are only a projection cache, not display identity. */
internal class RenderedSaveNotification(
    val name: String,
    val phase: SavePhase,
    val percent: Int?,
    val error: String?,
    var progressBits: Int,
)

internal fun durableSaveNeedsProgressNotification(job: PendingSave): Boolean =
    !job.catalogHandoff

internal fun renderedSaveNotification(job: PendingSave, previous: RenderedSaveNotification? = null): RenderedSaveNotification {
    val progress = job.progress
    // Null and all NaNs render as indeterminate. Distinguish all other Float bits.
    val bits = progress?.toBits() ?: 0x7fc00000
    val percent = if (previous != null && previous.progressBits == bits) previous.percent
        else progress?.let(CapturePolicy::savePercent)?.takeIf { it >= 0 }
    if (previous != null && previous.name == job.displayName && previous.phase == job.phase &&
        previous.percent == percent && previous.error == job.error) {
        previous.progressBits = bits
        return previous
    }
    return RenderedSaveNotification(job.displayName, job.phase, percent, job.error, bits)
}
