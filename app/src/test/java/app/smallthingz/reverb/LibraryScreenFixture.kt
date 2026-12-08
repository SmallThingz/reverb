package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.LibraryDetailMode
import app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

// Before API 33 AndroidX protects non-exported receivers with the app's signature
// permission. Robolectric can parse the declaration without granting it at install.
internal fun grantDeclaredReceiverPermission(activity: Activity) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
    val app = activity.application
    assertEquals(app.packageName, activity.packageName)
    val permission = "${activity.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
    val pm = activity.packageManager
    val declared = pm.getPermissionInfo(permission, 0)
    assertEquals(activity.packageName, declared.packageName)
    assertEquals(PermissionInfo.PROTECTION_SIGNATURE, declared.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE)
    val requested = pm.getPackageInfo(activity.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions
    assertTrue("Manifest must request $permission", permission in requested.orEmpty())
    if (activity.checkSelfPermission(permission) == PackageManager.PERMISSION_DENIED) {
        shadowOf(app).grantPermissions(permission)
    }
    assertEquals(PackageManager.PERMISSION_GRANTED, activity.checkSelfPermission(permission))
}

internal class LibraryScreenFixture(
    rowIo: CoroutineDispatcher = Dispatchers.IO,
    describeLocation: (Context, RecordingEntity) -> String = ::describeRecordingLocation,
) : AutoCloseable {
    val owner = run {
        // Robolectric's legacy WindowSession fixes APP_VISIBLE when it first registers the decor.
        val option = "robolectric.areWindowsMarkedVisible"
        val previous = System.setProperty(option, "true")
        try {
            Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
        } finally {
            if (previous == null) System.clearProperty(option) else System.setProperty(option, previous)
        }
    }
    init { grantDeclaredReceiverPermission(owner.get()) }
    private val main = shadowOf(Looper.getMainLooper())
    fun idle() { main.idle() }
    val a = recording("A")
    val b = recording("B")
    var catalog = listOf(a, b)
    var scanGate: CompletableDeferred<List<RecordingEntity>>? = null
    var invalidations = 0
        private set
    var scans = 0
    var consumed = 0
    val starts = mutableListOf<RecordingEntity>()
    val details = mutableListOf<Detail>()
    var serviceAccepts = true
    val transport = MutableStateFlow(RecordingPlaybackState())
    var measured: IntArray? = null
    val placements = mutableListOf<Pair<String, Int>>()
    val host = object : NativeScreenHost {
        override val activity = owner.get()
        override fun navigate(route: String) = error(route)
        override fun invalidate() { invalidations++ }
        override fun viewportPosition(rows: List<String>) = measured?.copyOf()
        override fun restoreViewport(rows: List<String>, index: Int, offset: Int) { placements += rows[index] to offset }
        override fun previewTheme(mode: AppThemeMode?) = Unit
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permissions")
    }
    var renameRecording: suspend (Context, RecordingEntity, String) -> RecordingEntity? =
        { context, row, name -> RecordingRepository.rename(context, row, name) }
    // Only physical-readout tests opt in; other tests keep the plain View and no raster owner.
    var makeTestDetail: ((Context, String, Int, () -> Unit) -> Detail)? = null
    val screen = NativeLibraryScreen(host, knownRecordings = { catalog }, refreshRecordings = {
        scans++
        scanGate?.await() ?: catalog
    }, openDetail = { context, row, id, _, changed, _ ->
        check(details.all { it.closed }) { "Previous range owner still mounted" }
        (makeTestDetail?.invoke(context, id, row.durationMillis.toInt(), changed)
            ?: Detail(id, View(context), row.durationMillis.toInt(), changed)).also(details::add)
    }, playSaved = { context, row ->
        starts += row
        if (!serviceAccepts) RecordingPlayback.play(context, row)
    },
        stopPlayback = {}, submitDeletion = { _, rows ->
            CompletableDeferred(RecordingDeletionBatchResult(List(rows.size) { false }, false))
        }, playbackState = transport, rowIo = rowIo, describeLocation = describeLocation,
        renameRecording = { context, row, name -> renameRecording(context, row, name) })

    fun recording(name: String) = RecordingEntity(id = "/Music/$name.wav", displayName = "$name.wav",
        mimeType = "audio/wav", startedAtMillis = 1000, durationMillis = 2000, sizeBytes = 8000,
        codecSummary = "PCM", directoryId = "Music", storageType = RecordingStorageType.FILE, fileIdentity = "inode-$name")
    fun start() { screen.start(); idle() }
    fun page() = screen.page()

    fun pageShowingSlot(id: String): NativePage {
        val initial = page()
        val window = checkNotNull(initial.libraryWindow)
        val index = window.slots.indexOfFirst { it.id == id }
        check(index >= 0) { "No catalog slot $id at revision ${window.revision}" }
        if (index in window.first until window.endExclusive) return initial
        window.request(window.revision, index, index + 1)
        idle()
        return page().also { shown ->
            val visible = checkNotNull(shown.libraryWindow)
            assertEquals(window.revision, visible.revision)
            assertEquals(id, visible.slots[index].id)
            assertTrue(index in visible.first until visible.endExclusive)
        }
    }

    fun mountInfoLocation() {
        val target = checkNotNull(page().detailTarget)
        assertEquals(LibraryDetailMode.INFO, target.mode)
        val rowId = target.key + ".open"
        val shown = pageShowingSlot(rowId)
        val window = checkNotNull(shown.libraryWindow)
        val location = shown.items.single { it.id == target.key + ".location" }
        assertEquals(rowId, window.slots[window.itemRows.getValue(location.id)].id)
        val label = TextView(host.activity).apply { tag = location.id; text = location.value }
        host.activity.setContentView(label)
        assertTrue(label.isAttachedToWindow && label.isShown && label.windowVisibility == View.VISIBLE)
        checkNotNull(shown.libraryInfo).mount(label)
    }

    fun row(record: RecordingEntity) = page().items.single { it.label == record.displayName && it.kind.startsWith("library-recording") }
    fun tap(id: String, value: String = "") {
        val shown = page()
        val menu = shown.anchoredMenu
        val admitted = if (menu == null) shown.items.any { it.id == id && it.enabled }
            else id == menu.dismissId || menu.actions.any { it.id == id && it.enabled }
        assertTrue("Action $id", admitted)
        screen.action(id, value)
        idle()
    }
    fun menu(record: RecordingEntity, option: String) {
        val id = row(record).id
        tap(id, "long-press")
        tap("$id.$option")
    }
    fun request(record: RecordingEntity, token: String = "notification") {
        screen.openSavedRecording(RecordingPlaybackRequest(token, record.id, record.storageType, record.fileIdentity)) { consumed++ }
        idle()
    }
    override fun close() {
        screen.close()
        owner.pause().stop().destroy()
    }

    // The screen owns admission and release. This port lets the test hold prepare and waveform
    // completion across lifecycle events without opening a device audio track or loading JNI.
    open class Detail(override val id: String, override val view: View, override val duration: Int,
                      private val onTargetChanged: () -> Unit = {}) : NativeLibraryDetail {
        override var start = 0
        override var end = duration
        override var cursor = 0
        override var trimming = false
        override val readoutPreparing = false
        override val previewPlaying = false
        override var prepared = false
        override var loadingWaveform = true
        override val touchedPosition = false
        var pending: Pair<Int, Int>? = null
        override val selectedStart get() = pending?.first ?: start
        override val selectedEnd get() = pending?.second ?: end
        override val gestureActive = false
        override fun boundary(isStart: Boolean, millis: Int) {
            if (isStart) start = millis else end = millis
            cursor = millis
        }
        var selectedStartBoundary = true
            private set
        override val trimActiveStart: Boolean? get() = if (trimming && !closed) selectedStartBoundary else null
        val focusSelections = mutableListOf<Boolean>()
        override var fineSeekKey: Any = Any()
            private set
        override fun selectBoundary(isStart: Boolean): Boolean {
            if (closed || !trimming || !prepared || duration <= 0 || gestureActive) return false
            focusSelections += isStart
            if (selectedStartBoundary != isStart) {
                selectedStartBoundary = isStart
                fineSeekKey = Any()
                onTargetChanged()
            }
            return true
        }
        override fun beginFineSeek(initialRate: Float, admitted: () -> Boolean): NativeFineSeekGesture? = null
        override fun cancelFineSeek() = Unit
        var interactiveTrims = 0
        var closed = false
        val waveformReads = mutableListOf<RecordingEntity>()
        val seeks = mutableListOf<Int>()
        override fun loadWaveform(recording: RecordingEntity) { waveformReads += recording }
        override fun setResumed(resumed: Boolean) = Unit
        override fun playback(state: RecordingPlaybackState) = Unit
        override fun trim() { interactiveTrims++; trimming = true }
        override fun restoreTrim(from: Int, until: Int) { trimming = true; pending = from to until }
        override fun leaveTrim() { trimming = false }
        override fun seek(millis: Int) { seeks += millis; cursor = millis }
        override fun interval(lower: Int, upper: Int) { start = lower; end = upper }
        override fun stopPreview() = Unit
        override fun togglePreview() = error("Unexpected preview")
        override fun close() { check(!closed); closed = true }
    }
}
