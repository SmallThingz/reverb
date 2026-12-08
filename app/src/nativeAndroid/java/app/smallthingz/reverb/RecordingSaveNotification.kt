package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone
import app.smallthingz.nativecomponents.reverb.EntryPolicy.launchIntent

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.UUID

private val backgroundRecordingResultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private const val RECORDING_SAVED_NOTIFICATION_ID = 43
private const val RECORDING_SAVE_FAILED_NOTIFICATION_ID = 44
private const val RECORDING_SAVED_NOTIFICATION_TAG_PREFIX = "recording-saved:"
private const val RECORDING_SAVED_NOTIFICATION_ACTION_PREFIX = ".action.OPEN_SAVED_RECORDING."

internal fun recordingSavedNotificationKey(recordingId: String): String =
    UUID.nameUUIDFromBytes(recordingId.toByteArray(Charsets.UTF_8)).toString()

internal fun recordingSavedNotificationTag(recordingId: String): String =
    RECORDING_SAVED_NOTIFICATION_TAG_PREFIX + recordingSavedNotificationKey(recordingId)

internal fun recordingSavedPendingIntentKey(recordingId: String, fileIdentity: String): String {
    require(recordingId.isNotBlank()) { "Recording ID is required" }
    require(fileIdentity.isNotBlank()) { "Recording identity is required" }
    return UUID.nameUUIDFromBytes(
        (recordingId + "\u0000" + fileIdentity).toByteArray(Charsets.UTF_8),
    ).toString()
}

internal fun recordingSavedPendingIntentAction(
    packageName: String,
    recordingId: String,
    fileIdentity: String,
): String = packageName + RECORDING_SAVED_NOTIFICATION_ACTION_PREFIX +
    recordingSavedPendingIntentKey(recordingId, fileIdentity)

private fun releaseCaptureTimelineSnapshotOffMain(snapshot: ReverbService.TimelineSnapshot) {
    backgroundRecordingResultScope.launch {
        snapshot.releaseBestEffort()
    }
}

internal fun closeCaptureSnapshotsBestEffort(
    vararg snapshots: Closeable?,
    timelineRelease: (ReverbService.TimelineSnapshot) -> Unit = ::releaseCaptureTimelineSnapshotOffMain,
) {
    snapshots.forEach { snapshot ->
        when (snapshot) {
            is ReverbService.TimelineSnapshot -> timelineRelease(snapshot)
            null -> Unit
            else -> runCatching { snapshot.close() }
        }
    }
}

internal fun detachedSaveSuccessNeedsInAppFallback(
    notificationsEnabled: Boolean,
    channelEnabled: Boolean,
    runtimePermissionRequired: Boolean,
    runtimePermissionGranted: Boolean,
): Boolean = !notificationsEnabled || !channelEnabled ||
    (runtimePermissionRequired && !runtimePermissionGranted)

internal inline fun deliverDetachedSaveSuccess(
    notificationAvailable: () -> Boolean,
    notify: () -> Unit,
    fallback: () -> Unit,
): Boolean {
    val notified = try {
        if (!notificationAvailable()) {
            false
        } else {
            notify()
            true
        }
    } catch (_: Exception) {
        false
    }
    if (!notified) fallback()
    return notified
}

private fun ensureCaptureResultNotificationChannel(context: Context) {
    ReverbNotificationChannels.ensure(context, ReverbNotificationChannel.SAVE_RESULTS)
}

class NotifyFileReceiver(
    context: Context,
) : ReverbService.AudioFileReceiver {
    private val appContext = context.applicationContext
    override fun fileReady(recording: RecordingEntity) = fileReady(recording, null)

    /** A precomputed Quick Save detail changes presentation, not saved-output ownership. */
    internal fun fileReady(recording: RecordingEntity, message: String?) {
        backgroundRecordingResultScope.launch {
            var preparedNotification: Notification? = null
            deliverDetachedSaveSuccess(
                notificationAvailable = {
                    // Normal Save ensures the channel first; Quick Save builds its base below.
                    if (message == null) ensureCaptureResultNotificationChannel(appContext)
                    val notificationManager = NotificationManagerCompat.from(appContext)
                    val platformNotificationManager = if (message == null)
                        appContext.getSystemService(NotificationManager::class.java) else null
                    val runtimePermissionRequired = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    val runtimePermissionGranted = !runtimePermissionRequired ||
                        ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED
                    // Retain Quick Save's availability-time construction and exception boundary.
                    if (message != null) preparedNotification = buildCaptureNotification(appContext, recording)
                    !detachedSaveSuccessNeedsInAppFallback(
                        notificationsEnabled = notificationManager.areNotificationsEnabled(),
                        channelEnabled = (if (message == null) platformNotificationManager
                            else appContext.getSystemService(NotificationManager::class.java))
                            ?.getNotificationChannel(ReverbService.NOTIFICATION_CHANNEL_ID)
                            ?.importance
                            ?.let { importance -> importance != NotificationManager.IMPORTANCE_NONE }
                            ?: false,
                        runtimePermissionRequired = runtimePermissionRequired,
                        runtimePermissionGranted = runtimePermissionGranted,
                    )
                },
                notify = {
                    if (message == null) {
                        NotificationManagerCompat.from(appContext).notify(
                            recordingSavedNotificationTag(recording.id),
                            RECORDING_SAVED_NOTIFICATION_ID,
                            buildCaptureNotification(appContext, recording),
                        )
                    } else {
                        val notification = Notification.Builder.recoverBuilder(
                            appContext, requireNotNull(preparedNotification),
                        ).setContentText(message)
                            .setStyle(Notification.BigTextStyle().bigText("$message\n${recording.displayName}"))
                            .build()
                        NotificationManagerCompat.from(appContext).notify(
                            recordingSavedNotificationTag(recording.id), RECORDING_SAVED_NOTIFICATION_ID, notification,
                        )
                    }
                },
                fallback = {
                    AppFeedbackCenter.post(message ?: appContext.getString(R.string.recording_saved), FeedbackTone.SUCCESS)
                },
            )
        }
    }

    override fun fileFailed(message: String, error: Throwable?) {
        val normalized = normalizedCaptureSaveFailureMessage(
            message = message,
            fallback = appContext.getString(R.string.save_failed),
        )
        val text = if (normalized == appContext.getString(R.string.save_failed))
            actionableErrorMessage(appContext, normalized, error) else normalized
        AppFeedbackCenter.post(text, FeedbackTone.ERROR)
        backgroundRecordingResultScope.launch {
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ActivityCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) return@launch
            runCatching {
                NotificationManagerCompat.from(appContext).notify(
                    RECORDING_SAVE_FAILED_NOTIFICATION_ID,
                    buildCaptureFailureNotification(appContext, text),
                )
            }
        }
    }
}

internal fun normalizedCaptureSaveFailureMessage(message: String, fallback: String): String =
    message.trim().ifBlank { fallback.trim() }

fun buildCaptureNotification(context: Context, recording: RecordingEntity): Notification {
    ensureCaptureResultNotificationChannel(context)
    val intent = RecordingPlaybackRequest.intentFor(context, recording)
    val pendingIntent = PendingIntent.getActivity(
        context,
        0,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    return NotificationCompat.Builder(context, ReverbService.NOTIFICATION_CHANNEL_ID)
        .setContentTitle(context.getString(R.string.recording_saved))
        .setContentText(recording.displayName)
        .setSmallIcon(R.drawable.ic_notification_saved)
        .setContentIntent(pendingIntent)
        .setAutoCancel(true)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setCategory(NotificationCompat.CATEGORY_STATUS)
        .build()
}

internal fun buildCaptureFailureNotification(context: Context, message: String): Notification {
    ensureCaptureResultNotificationChannel(context)
    val text = normalizedCaptureSaveFailureMessage(message, context.getString(R.string.save_failed))
    val pendingIntent = PendingIntent.getActivity(
        context,
        1,
        launchIntent(context).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    return NotificationCompat.Builder(context, ReverbService.NOTIFICATION_CHANNEL_ID)
        .setContentTitle(context.getString(R.string.save_failed))
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setSmallIcon(R.drawable.ic_notification_recording)
        .setContentIntent(pendingIntent)
        .setAutoCancel(true)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setCategory(NotificationCompat.CATEGORY_ERROR)
        .build()
}
