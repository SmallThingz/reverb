@file:Suppress("UNUSED_PARAMETER")
package app.smallthingz.reverb

// Resource IDs and type flags are fixture values. Exercise the service's exact call sequence.
object ServiceInfo {
    const val FOREGROUND_SERVICE_TYPE_MICROPHONE = 128
    const val FOREGROUND_SERVICE_TYPE_DATA_SYNC = 1
}
object R {
    object string {
        const val app_name = 1
        const val quick_tile_recording = 2
        const val clearing_buffer = 3
        const val updating_buffer_retention = 4
        const val saving = 5
        const val quick_save = 6
    }
    object drawable { const val ic_notification_recording = 7; const val ic_qs_quick_save = 8 }
}
object Looper { fun myLooper() = this; fun getMainLooper() = this }
object Build { object VERSION { var SDK_INT = 28 }; object VERSION_CODES { const val Q = 29 } }
object Log { fun w(tag: String, msg: String, error: RuntimeException) {} }
class MainActivity
class Intent(service: Trace, type: Class<*>) { fun setAction(action: String) = this }
object PendingIntent {
    const val FLAG_IMMUTABLE = 1
    const val FLAG_UPDATE_CURRENT = 2
    fun getActivity(trace: Trace, id: Int, intent: Intent, flags: Int) = Unit
    fun getForegroundService(trace: Trace, id: Int, intent: Intent, flags: Int) = trace.mark("action:$id/$flags")
}
class Notification
class NotificationManager(val trace: Trace) { fun notify(id: Int, notification: Notification) = trace.mark("notify") }
object NotificationCompat {
    const val PRIORITY_LOW = 1
    class Builder(val trace: Trace, channel: String) {
        fun setContentTitle(value: String) = apply { trace.mark("title:$value") }
        fun setContentText(value: String) = apply { trace.mark("text:$value") }
        fun setSmallIcon(icon: Int) = this
        fun setContentIntent(intent: Unit) = this
        fun setPriority(priority: Int) = this
        fun setOngoing(value: Boolean) = this
        fun setOnlyAlertOnce(value: Boolean) = apply { trace.mark("once:$value") }
        fun addAction(icon: Int, text: String, action: Unit) = trace.mark("add")
        fun build() = Notification().also { trace.mark("build") }
    }
}
open class Trace(private val bits: Int, private val failure: String) {
    val FOREGROUND_NOTIFICATION_ID = 1
    val BACKGROUND_NOTIFICATION_CHANNEL_ID = "capture"
    val TAG = "trace"
    val ACTION_QUICK_SAVE = "save"
    val STOP_FOREGROUND_REMOVE = 1
    var serviceDestroying = false
    var foregroundServiceTimedOut = false
    var publishedRecordingNotificationText: Int? = null
    var foregroundServiceTypes = 0
    var micStatus = 9
    var armed = false
    val events = mutableListOf<String>()
    fun flag(mask: Int) = bits and mask != 0
    fun mark(name: String) {
        events += name
        if (armed && name == failure) error(name)
    }
    fun getString(id: Int) = id.toString().also { mark("resource") }
    fun recordingNotificationText() = micStatus.also { mark("status") }
    fun getSystemService(type: Class<*>) = if (flag(128)) null else NotificationManager(this)
    fun getConfiguredQuickSaveEnabled(service: Trace) = flag(8).also { mark("preference") }
    fun startForeground(id: Int, notification: Notification, types: Int? = null) = mark("start:$types")
    fun stopForeground(mode: Int) = mark("stop")
}

fun main() {
    val masks = listOf(0, 1, 2, 128, 129, 130, -1, Int.MIN_VALUE)
    val flags = listOf(false, true)
    for (a in flags) for (b in flags) {
        for (c in flags) for (d in flags) {
            check(foregroundServiceTypesForWork(a,b,c,d) == oldTypes(a,b,c,d))
        }
        for (mask in masks) {
            check(retentionMaintenanceHasProtectedLifetime(a,b,mask) == oldProtected(a,b,mask))
            check(exportShouldRefreshDataSyncNotification(mask) == oldExport(mask))
            check(clearShouldRefreshDataSyncNotification(mask,b) == oldClear(mask,b))
        }
    }
    var cases = 0
    for (sdk in listOf(28, 29)) for (mask in masks) for (bits in 0..255) {
        Build.VERSION.SDK_INT = sdk
        for (failure in listOf("", "resource", "status", "preference", "build", "start:null", "start:$mask", "notify", "stop")) {
            val expected = LegacyService(bits, failure).run(mask)
            val actual = ReverbService(bits, failure).run(mask)
            check(actual == expected) { "$sdk/$mask/$bits/$failure: $expected != $actual" }
            cases++
        }
    }
    println("PASS $cases notification traces plus foreground role and refresh gates")
}
