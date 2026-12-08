package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeLibraryRevealPlacement
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.reverb.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal fun placementRecord(index: Int): RecordingEntity {
    val row = RecordingEntity("/placement/$index.wav", "Row $index.wav", "audio/wav",
        1_700_000_000_000L, 2_000L, 64_044L, "PCM", RecordingStorageType.FILE, "/placement",
        "identity-$index", createdAtMillis = 1L, lastSeenAtMillis = 1L)
    return row.copy(waveformData = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { .4f }),
        waveformRevision = recordingWaveformRevision(row))
}

/** Production page, Rust scene, Android controls and window placement share the Activity's frame clock. */
internal class LibraryPlacementMount(
    val activity: ComponentActivity,
    var records: List<RecordingEntity>,
    playback: RecordingPlaybackState,
    width: Int,
    height: Int,
) : AutoCloseable {
    val transport = MutableStateFlow(playback)
    val starts = mutableListOf<RecordingEntity>()
    val requests = mutableListOf<NativeLibraryRevealPlacement>()
    val host = FrameLayout(activity)
    val save = PendingSave(UUID.randomUUID().toString(), "Placement pending save", 1L, 1000L, SavePhase.SAVING)
    val window = NativeReverbWindow(activity, host, NativeBlobBinding(activity), onAction = ::dispatch)
    private var closed = false
    private val render = Runnable { if (!closed) present() }
    private val screenHost = object : NativeScreenHost {
        override val activity get() = this@LibraryPlacementMount.activity
        override fun invalidate() {
            host.removeCallbacks(render)
            host.postOnAnimation(render)
        }
        override fun viewportPosition(rows: List<String>) = window.viewportPosition("library", rows)
        override fun restoreViewport(rows: List<String>, index: Int, offset: Int) =
            window.restoreViewport("library", rows, index, offset)
        override fun restoreLibraryReveal(rows: List<String>, index: Int, placement: NativeLibraryRevealPlacement) {
            requests += placement
            window.restoreViewport("library", rows, index, 0, reveal = placement)
        }
        override fun navigate(route: String) = error(route)
        override fun previewTheme(mode: AppThemeMode?) = Unit
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
    }
    private var scanGate: CompletableDeferred<List<RecordingEntity>>? = null
    val screen = NativeLibraryScreen(screenHost, knownRecordings = { records },
        refreshRecordings = { scanGate?.await() ?: records },
        playbackState = transport, playSaved = { _, row -> starts += row },
        rowIo = Dispatchers.Main.immediate, describeLocation = { _, row -> row.id })
    lateinit var page: NativePage
        private set
    val model get() = checkNotNull(page.libraryWindow)
    val ids get() = model.slots.map { it.id }
    val viewport get() = checkNotNull(window.libraryViewport)

    init {
        val outer = FrameLayout(activity)
        outer.addView(host, FrameLayout.LayoutParams(dp(width), dp(height)))
        activity.setContentView(outer)
    }
    fun dp(n: Int) = (n * activity.resources.displayMetrics.density).roundToInt()
    fun start(saved: Bundle?) {
        saved?.let(screen::restoreState)
        window.setStarted(true)
        screen.start()
        present()
    }
    fun present() {
        page = screen.page()
        window.present("library", page)
    }
    private fun dispatch(id: String, value: String): Boolean {
        val menu = page.anchoredMenu
        if (menu != null && !window.consumeAnchoredMenuAction(id)) return false
        screen.action(id, value)
        return true
    }
    fun tag(id: String): View? = host.findViewWithTag(id)
    fun rowId(row: RecordingEntity) = page.items.single {
        it.kind.startsWith("library-recording") && it.label == row.displayName
    }.id
    fun rowButton(row: RecordingEntity): Button {
        val matches = arrayListOf<View>()
        host.findViewsWithText(matches, row.displayName, View.FIND_VIEWS_WITH_TEXT)
        return matches.filterIsInstance<Button>().single { it.text.toString().substringBefore('\n') == row.displayName }
    }
    fun top(view: View): Int {
        fun y(v: View) = IntArray(2).also(v::getLocationOnScreen)[1]
        return y(view) - y(viewport)
    }
    /** Drag the production physical-right thumb to a fraction of its measured track. */
    fun dragThumb(fraction: Float) {
        val extent = viewport.height - viewport.paddingTop - viewport.paddingBottom
        val content = viewport.getChildAt(0).height
        val maximum = content - extent
        check(maximum > 0)
        val thumb = (extent.toFloat() * extent / content).coerceIn(dp(24).toFloat(), extent.toFloat())
        val travel = extent - thumb
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, progress: Float) {
            val y = viewport.paddingTop + travel * progress + thumb * .5f
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, viewport.width - 1f, y, 0)
            try { assertTrue(viewport.dispatchTouchEvent(e)) } finally { e.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, viewport.scrollY.toFloat() / maximum)
        send(MotionEvent.ACTION_MOVE, fraction)
        send(MotionEvent.ACTION_UP, fraction)
    }
    fun restore(index: Int, offset: Int) = window.restoreViewport("library", ids, index, offset)
    fun explicit(row: RecordingEntity) {
        var consumed = false
        screen.openSavedRecording(RecordingPlaybackRequest(UUID.randomUUID().toString(),
            row.id, row.storageType, row.fileIdentity)) { consumed = true }
        present()
        assertTrue("Verified notification completed", consumed)
    }
    fun prepend() {
        val new = placementRecord(-1).copy(startedAtMillis = records.first().startedAtMillis + 86_400_000L)
        val gate = CompletableDeferred<List<RecordingEntity>>()
        scanGate = gate
        // Two measured catalogs reach the same viewport before its first posted correction.
        DurableSaveJobs.publish(save)
        present()
        assertTrue("save-job:" + save.id in ids)
        val completed = save.copy(id = save.id + "-completed", publishedRecordingId = new.id,
            publishedRecordingIdentity = new.fileIdentity)
        try {
            // A newly retired, published output admits a real authoritative refresh even when
            // an unrelated pending-job insertion alone needs no scan.
            DurableSaveJobs.publish(completed)
            DurableSaveJobs.remove(completed.id)
            records = listOf(new) + records
            gate.complete(records)
            present()
            // An equal publication must not revoke the queued geometry's placement.
            present()
        } finally {
            scanGate = null
            DurableSaveJobs.remove(completed.id)
            DurableSaveJobs.acknowledgePublished(mapOf(new.id to new.fileIdentity))
        }
    }
    fun settle() {
        repeat(3) {
            val frame = CountDownLatch(1)
            runOnDeviceMain { host.postOnAnimation { host.post { frame.countDown() } } }
            assertTrue("Activity did not draw", frame.await(5, TimeUnit.SECONDS))
        }
    }
    override fun close() {
        closed = true
        host.removeCallbacks(render)
        try { screen.close() } finally {
            try { window.close() } finally { DurableSaveJobs.remove(save.id) }
        }
    }
}

internal fun withLibraryPlacement(
    records: List<RecordingEntity> = List(30, ::placementRecord),
    playback: RecordingPlaybackState = RecordingPlaybackState(),
    saved: Bundle? = null,
    width: Int = 320,
    height: Int = 310,
    beforeFirstFrame: LibraryPlacementMount.() -> Unit = {},
    body: LibraryPlacementMount.() -> Unit,
) {
    ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
        var opened: LibraryPlacementMount? = null
        try {
            scenario.onActivity {
                opened = LibraryPlacementMount(it, records, playback, width, height)
            }
            val mount = checkNotNull(opened)
            mount.settle()
            scenario.onActivity {
                assertTrue(it.hasWindowFocus())
                mount.start(saved)
                mount.beforeFirstFrame()
            }
            mount.settle()
            mount.body()
        } finally { scenario.onActivity { opened?.close() } }
    }
}

@RunWith(AndroidJUnit4::class)
class NativeLibraryRecyclerPlacementTest {
    @Test fun prependedPendingSaveAndRecordingKeepThePlacedViewportAtAbsoluteTop() = withLibraryPlacement {
        lateinit var old: String
        runOnDeviceMain {
            old = ids.first()
            assertEquals(0, viewport.scrollY)
            assertNotNull(tag(old))
            prepend()
        }
        settle()
        runOnDeviceMain {
            assertNotEquals(old, ids.first())
            assertEquals("save-job:" + save.id, ids.first())
            assertEquals(0, viewport.scrollY)
            assertTrue(top(checkNotNull(tag(ids.first()))) in 0 until viewport.height)
            assertArrayEquals(intArrayOf(0, 0), window.viewportPosition("library", ids))
        }
    }

    @Test fun prependedRowsKeepTheScrolledRecordingAndItsPixelOffset() = withLibraryPlacement {
        val row = records[11]
        var index = -1
        lateinit var anchor: Button
        runOnDeviceMain { index = ids.indexOf(rowId(row)); restore(index, 17) }
        settle()
        runOnDeviceMain {
            anchor = rowButton(row)
            assertEquals(-17, top(anchor))
            prepend()
        }
        settle()
        runOnDeviceMain {
            assertSame(anchor, rowButton(row))
            assertEquals(-17, top(anchor))
            assertEquals(index + 3, ids.indexOf(rowId(row)))
            assertArrayEquals(intArrayOf(index + 3, 17), window.viewportPosition("library", ids))
        }
    }

    @Test fun catalogUpdateWhileRevealIsPendingPlacesTheRecordingAtItsNewIndex() = withLibraryPlacement {
        val row = records[13]
        lateinit var id: String
        var index = -1
        runOnDeviceMain {
            id = rowId(row)
            index = ids.indexOf(id)
            explicit(row)
            assertTrue(requests.single().active)
            prepend()
            assertTrue(requests.single().active)
            assertEquals(id, requests.single().rowId)
        }
        settle()
        runOnDeviceMain {
            assertEquals(index + 3, ids.indexOf(id))
            val name = checkNotNull(tag(id.removeSuffix(".open") + ".name"))
            assertEquals(0, top(name))
            assertArrayEquals(intArrayOf(index + 3, 0), window.viewportPosition("library", ids))
            assertFalse(requests.single().active)
        }
    }
}
