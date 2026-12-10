package app.smallthingz.reverb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.BidiFormatter
import android.view.View
import androidx.core.content.ContextCompat
import java.io.Closeable

internal fun nativeLibraryRowMetadata(context: Context, recording: RecordingEntity): String {
    val rtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
    val bidi = BidiFormatter.getInstance(rtl)
    return listOf(
        formatRecordingStartTimestamp(context, recording.startedAtMillis),
        formatSavedRecordingDuration(context, recording.durationMillis),
        formatShortFileSize(recording.sizeBytes),
    ).joinToString(" • ") { bidi.unicodeWrap(it) }
}

/** Keep day boundaries and recording times current even when the catalog itself does not change. */
internal fun observeNativeLibraryClock(context: Context, changed: () -> Unit): Closeable {
    val timeFormat = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = changed()
    }
    val timeZone = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = changed()
    }
    context.contentResolver.registerContentObserver(Settings.System.getUriFor(Settings.System.TIME_12_24), false, timeFormat)
    try {
        ContextCompat.registerReceiver(context, timeZone, IntentFilter(Intent.ACTION_TIMEZONE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    } catch (failure: RuntimeException) {
        context.contentResolver.unregisterContentObserver(timeFormat)
        throw failure
    }
    return Closeable {
        try {
            context.unregisterReceiver(timeZone)
        } finally {
            context.contentResolver.unregisterContentObserver(timeFormat)
        }
    }
}
