package app.smallthingz.reverb

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import java.io.File
import kotlin.math.roundToInt
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the actual playback flow, Library screen and JNI range view together. */
@RunWith(AndroidJUnit4::class)
class NativeLibraryPlaybackReopenTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var activity: ComponentActivity
    private lateinit var service: RecordingPlaybackService
    private lateinit var screen: NativeLibraryScreen
    private lateinit var frame: FrameLayout
    private val a = recording("a")
    private val b = recording("b")
    private var known = listOf(a, b)
    private var authoritative = listOf(a, b)
    private var pending: CompletableDeferred<List<RecordingEntity>>? = null
    private var publications = 0
    private val placements = mutableListOf<String>()

    private fun recording(name: String): RecordingEntity {
        val row = RecordingEntity("/Music/$name.wav", "$name.wav", "audio/wav", 1L, 2_000L,
            192_044L, "PCM", RecordingStorageType.FILE, "/Music", "identity-$name",
            createdAtMillis = 1L, lastSeenAtMillis = 1L)
        return row.copy(waveformData = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { .4f }),
            waveformRevision = recordingWaveformRevision(row))
    }

    private fun playing(row: RecordingEntity) = RecordingPlaybackState(recording = row, prepared = true,
        playing = true, wantsPlayback = true, positionMillis = 400, durationMillis = 2_000)

    @Before fun create() {
        activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        runOnDeviceMain {
            frame = FrameLayout(activity)
            activity.setContentView(frame)
            service = RecordingPlaybackService()
            RecordingPlayback.attach(service)
            screen = NativeLibraryScreen(object : NativeScreenHost {
                override val activity get() = this@NativeLibraryPlaybackReopenTest.activity
                override fun navigate(route: String) = error(route)
                override fun invalidate() { publications++ }
                override fun restoreViewport(rows: List<String>, index: Int, offset: Int) { placements += rows[index] }
                override fun previewTheme(mode: AppThemeMode?) = Unit
                override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
                override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
            }, knownRecordings = { known }, refreshRecordings = { pending?.await() ?: authoritative })
        }
    }

    @After fun close() = runOnDeviceMain {
        try { if (::screen.isInitialized) screen.close() }
        finally {
            if (::service.isInitialized) {
                RecordingPlayback.publish(service, RecordingPlaybackState())
                RecordingPlayback.detach(service)
            }
            if (::activity.isInitialized) activity.finish()
        }
    }

    @Test fun renamePageAtCompactAndExpandedViewports() {
        lateinit var surface: FrameLayout
        val priorTouchMode = activity.window.decorView.isInTouchMode
        val failures = mutableListOf<String>()
        val output = File(checkNotNull(activity.getExternalFilesDir(null)), "qa/library-rename/${System.currentTimeMillis()}")
        check(output.isDirectory || output.mkdirs())
        var renderer: NativeReverbWindow? = null
        fun descendants(v: View): Sequence<View> = sequence {
            yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(descendants(v.getChildAt(i)))
        }
        fun dp(n: Int) = (n * activity.resources.displayMetrics.density).roundToInt()
        fun present() = checkNotNull(renderer).present("library", screen.page())
        fun capture(name: String) {
            val image = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
            try {
                surface.draw(Canvas(image))
                File(output, "$name.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { image.recycle() }
        }
        val dispatched = mutableListOf<String>()
        try {
            instrumentation.setInTouchMode(true)
            runOnDeviceMain {
                activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                RecordingPlayback.publish(service, RecordingPlaybackState())
                known = listOf(a)
                authoritative = known
                screen.start()
                surface = FrameLayout(activity)
                frame.addView(surface, FrameLayout.LayoutParams(dp(240), dp(416)))
                renderer = NativeReverbWindow(activity, surface, NativeBlobBinding(activity)) { id, value ->
                    dispatched += id
                    screen.action(id, value)
                    true
                }
                checkNotNull(renderer).setDark(false)
                checkNotNull(renderer).setStarted(true)
                present()
            }
            instrumentation.waitForIdleSync()
            // 16dp side margins leave 208dp and 328dp. These straddle the 246dp
            // minimum for two 120dp action targets separated by the 6dp catalog gap.
            for ((w, h) in listOf(240 to 416, 360 to 560)) {
                var pageWindowId = -1
                runOnDeviceMain {
                    val pageNode = surface.createAccessibilityNodeInfo()
                    try {
                        pageWindowId = pageNode.windowId
                        assertTrue("Mounted Library page has no accessibility window", pageWindowId >= 0)
                    } finally {
                        if (Build.VERSION.SDK_INT < 33) {
                            @Suppress("DEPRECATION")
                            pageNode.recycle()
                        }
                    }
                    surface.layoutParams = FrameLayout.LayoutParams(dp(w), dp(h))
                    val row = descendants(surface).filterIsInstance<Button>().single {
                        it.text.toString().lineSequence().first() == a.displayName
                    }
                    assertTrue(row.performLongClick())
                    present()
                }
                instrumentation.waitForIdleSync()
                val renameLabel = activity.getString(R.string.rename_recording)
                val deadline = SystemClock.uptimeMillis() + 5000
                var clickedRename = false
                do {
                    val root = instrumentation.uiAutomation.rootInActiveWindow
                    if (root != null) {
                        val matches = root.findAccessibilityNodeInfosByText(renameLabel)
                        try {
                            val rename = matches.filter {
                                it.packageName == activity.packageName && it.windowId != pageWindowId &&
                                    it.className == Button::class.java.name && it.text?.toString() == renameLabel &&
                                    it.isVisibleToUser && it.isEnabled && it.isClickable
                            }
                            if (rename.isNotEmpty()) {
                                // The node action dispatches performAccessibilityAction on the popup button.
                                assertTrue(rename.single().performAction(AccessibilityNodeInfo.ACTION_CLICK))
                                clickedRename = true
                            }
                        } finally {
                            @Suppress("DEPRECATION")
                            matches.forEach { it.recycle() }
                            @Suppress("DEPRECATION")
                            root.recycle()
                        }
                    }
                    if (!clickedRename) SystemClock.sleep(32)
                } while (!clickedRename && SystemClock.uptimeMillis() < deadline)
                assertTrue("Mounted Rename menu button missing at ${w}x${h}dp", clickedRename)
                instrumentation.waitForIdleSync()
                runOnDeviceMain { present() }
                instrumentation.waitForIdleSync()
                val focusDeadline = SystemClock.uptimeMillis() + 5000
                var editorFocused = false
                var imeVisible = false
                do {
                    instrumentation.waitForIdleSync()
                    runOnDeviceMain {
                        val field = descendants(surface).filterIsInstance<EditText>().singleOrNull()
                        editorFocused = field?.isFocused == true && surface.findFocus() === field
                        val insets = ViewCompat.getRootWindowInsets(surface)
                        imeVisible = insets?.isVisible(WindowInsetsCompat.Type.ime()) == true &&
                            insets.getInsets(WindowInsetsCompat.Type.ime()).bottom > 0
                    }
                    if (!editorFocused || !imeVisible) SystemClock.sleep(32)
                } while ((!editorFocused || !imeVisible) && SystemClock.uptimeMillis() < focusDeadline)
                runOnDeviceMain {
                    capture("rename-${w}x${h}dp")
                    assertTrue("${w}x${h}dp first-open editor focus=$editorFocused IME visible=$imeVisible",
                        editorFocused && imeVisible)
                    assertEquals(dp(w), surface.width)
                    assertEquals(dp(h), surface.height)
                    val controls = descendants(surface).toList()
                    val field = controls.filterIsInstance<EditText>().single()
                    val buttons = controls.filterIsInstance<Button>()
                    val done = buttons.single { it.text.toString() == activity.getString(R.string.done) }
                    val cancel = buttons.single { it.text.toString() == activity.getString(R.string.common_cancel) }
                    fun bounds(v: View) = Rect(0, 0, v.width, v.height).also { surface.offsetDescendantRectToMyCoords(v, it) }
                    for (v in listOf(field, done, cancel)) {
                        val visible = Rect()
                        if (!v.getLocalVisibleRect(visible) || visible != Rect(0, 0, v.width, v.height))
                            failures += "${w}x${h}dp: clipped ${v.javaClass.simpleName} ${bounds(v)} visible=$visible"
                    }
                    assertTrue(field.height >= dp(56))
                    val saveBounds = bounds(done)
                    val cancelBounds = bounds(cancel)
                    if (w == 240) assertTrue(saveBounds.bottom <= cancelBounds.top)
                    else {
                        assertEquals(saveBounds.top, cancelBounds.top)
                        assertFalse(Rect.intersects(saveBounds, cancelBounds))
                    }
                    val ink = when {
                        Build.VERSION.SDK_INT >= 34 -> activity.getColor(android.R.color.system_on_surface_light)
                        Build.VERSION.SDK_INT >= 31 -> activity.getColor(android.R.color.system_neutral2_900)
                        else -> 0xff1d1b20.toInt()
                    }
                    assertEquals(ink, done.currentTextColor)
                    val node = field.createAccessibilityNodeInfo()
                    assertTrue(node.isEditable && node.isFocusable && node.isEnabled)
                    assertEquals("a", node.text.toString())
                    field.setSelection(0)
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
                        surface.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_DPAD_RIGHT))
                    assertSame(field, surface.findFocus())
                    assertEquals(1, field.selectionEnd)
                    if (w == 360) {
                        // A real IME can shrink the app below 560dp. Let the mounted window
                        // follow the actual remaining height for the separate keyboard capture.
                        surface.layoutParams = FrameLayout.LayoutParams(dp(w), FrameLayout.LayoutParams.MATCH_PARENT)
                    }
                    val actionNode = cancel.createAccessibilityNodeInfo()
                    assertTrue(actionNode.isEnabled && actionNode.isClickable)
                    assertEquals("android.widget.Button", actionNode.className.toString())
                    if (w == 240) {
                        val time = SystemClock.uptimeMillis()
                        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action,
                                cancelBounds.exactCenterX(), cancelBounds.exactCenterY(), 0)
                            try { assertTrue(surface.dispatchTouchEvent(event)) } finally { event.recycle() }
                        }
                    }
                }
                if (w == 360) {
                    val deadline = SystemClock.uptimeMillis() + 5000
                    var settled = false
                    var previous = -1 to -1
                    var stableSamples = 0
                    do {
                        instrumentation.waitForIdleSync()
                        runOnDeviceMain {
                            val insets = ViewCompat.getRootWindowInsets(surface)
                            val bottom = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                            val sample = surface.height to bottom
                            stableSamples = if (bottom > 0 && insets?.isVisible(WindowInsetsCompat.Type.ime()) == true &&
                                !surface.isLayoutRequested && previous == sample) stableSamples + 1 else 0
                            settled = stableSamples >= 3
                            previous = sample
                        }
                        if (!settled) SystemClock.sleep(32)
                    } while (!settled && SystemClock.uptimeMillis() < deadline)
                    runOnDeviceMain {
                        if (!settled) failures += "Software keyboard did not report stable visible IME insets"
                        capture(if (settled) "rename-ime" else "rename-ime-unsettled")
                        val controls = descendants(surface).toList()
                        val field = controls.filterIsInstance<EditText>().single()
                        val actions = controls.filterIsInstance<Button>().filter {
                            it.text.toString() == activity.getString(R.string.common_cancel) || it.text.toString() == activity.getString(R.string.done)
                        }
                        for (v in listOf(field) + actions) {
                            val r = Rect()
                            if (!v.getLocalVisibleRect(r) || r != Rect(0, 0, v.width, v.height))
                                failures += "IME viewport ${surface.width}x${surface.height}: clipped ${v.javaClass.simpleName} $r"
                        }
                        assertSame(field, surface.findFocus())
                        assertEquals(1, field.selectionEnd)
                        val cancel = actions.single { it.text.toString() == activity.getString(R.string.common_cancel) }
                        assertTrue(cancel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                        WindowCompat.getInsetsController(activity.window, surface).hide(WindowInsetsCompat.Type.ime())
                    }
                }
                instrumentation.waitForIdleSync()
                runOnDeviceMain {
                    assertTrue("Cancel did not reach the Library owner", dispatched.lastOrNull()?.endsWith(".cancel") == true)
                    dispatched.clear()
                    assertFalse(screen.page().items.any { it.id.endsWith(".name-edit") })
                    present()
                }
                instrumentation.waitForIdleSync()
            }
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        } finally {
            try { runOnDeviceMain { renderer?.close() } }
            finally { instrumentation.setInTouchMode(priorTouchMode) }
        }
    }

    private fun expanded(expected: RecordingEntity): NativeLibraryRangeView {
        val items = screen.page().items
        assertEquals(expected.displayName, items.singleOrNull { it.id.endsWith(".name") }?.label)
        val id = items.single { it.kind == "library-range" }.id
        RangeViewSlots.mount(frame, id, 0, 0, 320, 80)
        assertEquals(1, frame.childCount)
        assertFalse("Restoration issued a playback command", RecordingPlayback.hasPendingStart())
        return frame.getChildAt(0) as NativeLibraryRangeView
    }

    @Test fun metadataOnlyChangeRestoresThePlayingAssetAndReopenGetsAFreshRange() = runOnDeviceMain {
        val renamed = a.copy(displayName = "new label", lastSeenAtMillis = 900L)
        known = listOf(renamed)
        authoritative = known
        val transport = playing(a)
        RecordingPlayback.publish(service, transport)
        screen.start()
        val first = expanded(renamed)
        screen.stop()
        assertNull(first.parent)
        screen.start()
        val second = expanded(renamed)
        assertNotSame(first, second)

        val ended = transport.copy(playing = false, wantsPlayback = false, positionMillis = 2_000)
        RecordingPlayback.publish(service, ended)
        assertSame(second, expanded(renamed))
        screen.stop()
        screen.start()
        assertFalse(screen.page().items.any { it.kind == "library-range" })
        assertEquals(ended, RecordingPlayback.state.value)
        assertFalse(RecordingPlayback.hasPendingStart())
    }

    @Test fun hiddenPauseAndSourceSwitchDoNotPublishButReopenSamplesCurrentTransport() = runOnDeviceMain {
        RecordingPlayback.publish(service, playing(a))
        screen.start()
        expanded(a)
        screen.stop()
        val hidden = publications
        RecordingPlayback.publish(service, playing(a).copy(playing = false, wantsPlayback = false))
        RecordingPlayback.publish(service, playing(b))
        assertEquals(hidden, publications)
        screen.start()
        expanded(b)
        screen.stop()
        val paused = publications
        RecordingPlayback.publish(service, playing(b).copy(playing = false, wantsPlayback = true))
        assertEquals(paused, publications)
        screen.start()
        assertFalse(screen.page().items.any { it.kind == "library-range" })
    }

    @Test fun manualCollapseWinsUntilNextOpenEvenWhenPlaybackTicks() = runOnDeviceMain {
        RecordingPlayback.publish(service, playing(a))
        screen.start()
        val first = expanded(a)
        assertTrue(screen.back())
        assertNull(first.parent)
        RecordingPlayback.publish(service, playing(a).copy(positionMillis = 800))
        assertFalse(screen.page().items.any { it.kind == "library-range" })
        screen.stop()
        screen.start()
        assertNotSame(first, expanded(a))
    }

    @Test fun cheapCatalogMissRetainsOpeningIntentUntilAuthoritativeProof() = runOnDeviceMain {
        known = listOf(b)
        val gate = CompletableDeferred<List<RecordingEntity>>()
        pending = gate
        RecordingPlayback.publish(service, playing(a))
        screen.start()
        assertTrue(screen.page().items.any { it.label == b.displayName })
        assertFalse(screen.page().items.any { it.kind == "library-range" })
        val tick = playing(a).copy(positionMillis = 900)
        RecordingPlayback.publish(service, tick)
        assertTrue(gate.complete(listOf(a, b)))
        expanded(a)
        assertEquals(tick, RecordingPlayback.state.value)
    }

    @Test fun eachOpenRevealsTheRestoredRecordingOnceAndTicksDoNotRepeatTheReveal() = runOnDeviceMain {
        RecordingPlayback.publish(service, playing(a))
        screen.start()
        expanded(a)
        fun selectedSlot(): String {
            val page = screen.page()
            val id = page.items.single { it.kind == "library-range" }.id
            val window = requireNotNull(page.libraryWindow)
            return window.slots[window.itemRows.getValue(id)].id
        }
        val first = selectedSlot()
        assertEquals(listOf(first), placements)
        RecordingPlayback.publish(service, playing(a).copy(positionMillis = 950))
        screen.page()
        assertEquals(listOf(first), placements)
        screen.stop()
        screen.start()
        expanded(a)
        assertEquals(listOf(first, selectedSlot()), placements)
    }

    @Test fun revealRechecksTransportAndUserCancellationBeforeConsumption() = runOnDeviceMain {
        for (reason in listOf("pause", "source", "identity", "size", "storage", "scroll", "collapse", "hide")) {
            known = listOf(a, b)
            val gate = CompletableDeferred<List<RecordingEntity>>()
            pending = gate
            RecordingPlayback.publish(service, playing(a))
            screen.start()
            val window = requireNotNull(screen.page().libraryWindow)
            val before = placements.size
            // The host records invalidation without pulling page(), so the next reveal has not been consumed.
            gate.complete(known)
            assertEquals(a.id, screen.saveState().getString("id"))
            when (reason) {
                "pause" -> RecordingPlayback.publish(service, playing(a).copy(playing = false, wantsPlayback = true))
                "source" -> RecordingPlayback.publish(service, playing(b))
                "identity" -> RecordingPlayback.publish(service, playing(a.copy(fileIdentity = "replacement")))
                "size" -> RecordingPlayback.publish(service, playing(a.copy(sizeBytes = a.sizeBytes + 1)))
                "storage" -> RecordingPlayback.publish(service, playing(a.copy(storageType = RecordingStorageType.DOCUMENT)))
                "scroll" -> window.onUserScroll()
                "collapse" -> assertTrue(screen.back())
                "hide" -> screen.stop()
            }
            screen.page()
            assertEquals("Reveal survived $reason", before, placements.size)
            RecordingPlayback.publish(service, playing(a))
            screen.page()
            assertEquals("Rejected reveal retried after $reason", before, placements.size)
            screen.stop()
        }
    }
}
