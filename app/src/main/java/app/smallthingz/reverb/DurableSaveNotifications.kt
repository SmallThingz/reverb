package app.smallthingz.reverb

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
                        ReverbNotificationChannels.ensure(app, ReverbNotificationChannel.SAVE_RESULTS)
                        for (job in jobs) {
                            if (durableSaveNeedsProgressNotification(job)) desired[job.id] = job
                            else explicitlyFinished.add(job.id)
                        }
                        retirements.cancelMissing(explicitlyFinished, desired.keys, rendered.keys) { id ->
                            manager.cancel(durableSaveNotificationTag(id), DURABLE_SAVE_NOTIFICATION_ID)
                        }
                        if (readiness.loaded) {
                            // Also retire notifications left by a prior process, only after authoritative hydration.
                            manager.activeNotifications.forEach { active ->
                                val tag = active.tag ?: return@forEach
                                if (active.id != DURABLE_SAVE_NOTIFICATION_ID || !tag.startsWith(DURABLE_SAVE_TAG_PREFIX)) return@forEach
                                val id = tag.removePrefix(DURABLE_SAVE_TAG_PREFIX)
                                // A successful Service scan can precede its main-thread row adoption.
                                if (id !in desired && canRetireUnpresented(id)) {
                                    manager.cancel(tag, DURABLE_SAVE_NOTIFICATION_ID)
                                }
                            }
                            rendered.keys.retainAll(desired.keys)
                        }
                        if (!notificationDeliveryAvailable(app, manager)) {
                            ReverbNotificationChannels.retireLegacySaveProgress(manager)
                            return@collect
                        }
                        for (job in desired.values) {
                            val view = renderedSaveNotification(job)
                            if (rendered[job.id] == view) continue
                            manager.notify(durableSaveNotificationTag(job.id), DURABLE_SAVE_NOTIFICATION_ID,
                                buildNotification(app, job, view))
                            rendered[job.id] = view
                        }
                        ReverbNotificationChannels.retireLegacySaveProgress(manager)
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

internal data class RenderedSaveNotification(val name: String, val phase: SavePhase, val percent: Int?, val error: String?)

internal fun durableSaveNeedsProgressNotification(job: PendingSave): Boolean =
    !job.catalogHandoff

internal fun renderedSaveNotification(job: PendingSave): RenderedSaveNotification = RenderedSaveNotification(
    job.displayName, job.phase, job.progress?.let(CapturePolicy::savePercent)?.takeIf { it >= 0 }, job.error,
)
