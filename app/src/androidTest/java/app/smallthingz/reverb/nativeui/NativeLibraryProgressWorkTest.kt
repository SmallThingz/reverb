package app.smallthingz.reverb.nativeui

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.widget.doAfterTextChanged
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.reverb.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NativeLibraryProgressWorkTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun awaitLayout(reason: String, ready: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 5000
        do {
            instrumentation.waitForIdleSync()
            var reached = false
            runOnDeviceMain { reached = ready() }
            if (reached) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < until)
        fail(reason)
    }

    private enum class Interrupt { NONE, BEFORE_PLACEMENT, BEFORE_PROOF }

    private class Mount(val activity: ComponentActivity) : AutoCloseable {
        val frame = FrameLayout(activity)
        val transport = MutableStateFlow(RecordingPlaybackState())
        val catalog = List(100) { i ->
            val row = RecordingEntity("/Music/measure-$i.wav", "Track $i.wav", "audio/wav",
                if (i < 3) 172800000L else 1000L, 2000, 8000, "PCM", RecordingStorageType.FILE,
                "/Music", "measure-$i", createdAtMillis = 1000, lastSeenAtMillis = 1000)
            if (i == 80) row.copy(waveformData = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { .4f }),
                waveformRevision = recordingWaveformRevision(row)) else row
        }
        var gate: CompletableDeferred<List<RecordingEntity>>? = null
        var scans = 0
        val placements = mutableListOf<NativeLibraryRevealPlacement>()
        val starts = mutableListOf<RecordingEntity>()
        val dispatches = mutableListOf<String>()
        private var active = true
        val window = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { id, _ ->
            dispatches += id
            true
        }
        val screen = NativeLibraryScreen(object : NativeScreenHost {
            override val activity = this@Mount.activity
            override fun invalidate() {
                frame.post { if (active) present() }
            }
            override fun viewportPosition(rows: List<String>) = window.viewportPosition("library", rows)
            override fun restoreViewport(rows: List<String>, index: Int, offset: Int) {
                window.restoreViewport("library", rows, index, offset)
            }
            override fun restoreLibraryReveal(rows: List<String>, index: Int, placement: NativeLibraryRevealPlacement) {
                assertEquals(rows[index], placement.rowId)
                placements += placement
                window.restoreViewport("library", rows, index, 0, placement)
            }
            override fun navigate(route: String) = error(route)
            override fun previewTheme(mode: AppThemeMode?) = Unit
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        }, knownRecordings = { catalog }, refreshRecordings = {
            scans++
            gate?.await() ?: catalog
        }, playSaved = { _, row -> starts += row }, playbackState = transport)

        var presented: NativePage? = null
            private set

        fun present() {
            val page = screen.page()
            window.present("library", page)
            presented = page
        }
        fun start() {
            activity.setContentView(frame)
            window.setStarted(true)
            screen.start()
        }
        fun model() = checkNotNull(presented?.libraryWindow)
        override fun close() {
            active = false
            try { screen.close() } finally { window.close() }
        }
    }

    private fun withMount(test: Mount.() -> Unit) {
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        var mount: Mount? = null
        try {
            runOnDeviceMain {
                DurableSaveJobs.recovered()
                mount = Mount(activity)
                checkNotNull(mount).start()
            }
            checkNotNull(mount).test()
        } finally {
            runOnDeviceMain { try { mount?.close() } finally { activity.finish() } }
        }
    }

    @Test fun progressBindsRetainRealTextLeasesWhilePhaseAndRecyclingStillRefresh() = withMount {
        val job = PendingSave("mounted-progress-work", "Pending recording", 1000, 2000, SavePhase.SAVING, 0f)
        val jobId = "save-job:" + job.id
        val gaps = mutableListOf<String>()
        fun textViews(view: View): Sequence<TextView> = sequence {
            if (view is TextView) yield(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(textViews(view.getChildAt(i)))
        }
        fun views() = window.libraryViewport?.let(::textViews) ?: emptySequence()
        fun tagged(id: String) = views().singleOrNull { it.tag == id }
        fun percent(sample: Float) = activity.getString(R.string.save_job_progress,
            activity.getString(R.string.save_job_materializing), (sample * 100).toInt())
        fun update(next: PendingSave) = runOnDeviceMain { DurableSaveJobs.publish(next) }
        fun readout(save: PendingSave, value: String): TextView {
            val expected = "${save.displayName}\n$value"
            val status = save.error ?: activity.getString(when (save.phase) {
                SavePhase.SAVING -> R.string.save_job_materializing
                SavePhase.RECOVERING -> R.string.save_job_recovering
                SavePhase.QUEUED -> R.string.save_job_queued
                SavePhase.FAILED -> R.string.save_job_failed
            })
            awaitLayout("Missing measured save text $expected") {
                val item = presented?.items?.singleOrNull { it.id == jobId }
                item != null && item.saveJobPhase == save.phase && item.saveJobStatus == status && item.value == value &&
                    tagged(jobId)?.let { it.text.toString() == expected && it.height > 0 && it.getGlobalVisibleRect(Rect()) } == true
            }
            lateinit var view: TextView
            runOnDeviceMain {
                view = checkNotNull(tagged(jobId))
                val node = view.createAccessibilityNodeInfo()
                try {
                    assertTrue(view.isAttachedToWindow && view.height > 0 && node.isVisibleToUser)
                    assertEquals(expected, node.text.toString())
                    assertFalse(node.isClickable)
                    assertFalse(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                } finally { node.recycle() }
            }
            return view
        }
        // Measure the text origin within its slot, independent of toolbar and ScrollView offsets.
        fun headingInsets(): List<Int> {
            val viewport = checkNotNull(window.libraryViewport)
            val field = NativeReverbWindow::class.java.getDeclaredField("catalog").apply { isAccessible = true }
            val geometry = field.get(window) as NativeLibraryWindowHost
            val slots = model().slots
            fun screenY(view: View) = IntArray(2).also(view::getLocationOnScreen)[1]
            return slots.filter { it.kind == "heading" }.map { slot ->
                val heading = checkNotNull(tagged(slot.id))
                val slotY = checkNotNull(geometry.revealY(slot.id))
                val textY = heading.baseline - checkNotNull(heading.layout).getLineBaseline(0)
                screenY(heading) - screenY(viewport) + viewport.scrollY - viewport.paddingTop + textY - slotY
            }
        }
        fun dp(value: Int) = (activity.resources.displayMetrics.density * value).roundToInt()
        fun scroll(index: Int, offset: Int) = runOnDeviceMain {
            window.restoreViewport("library", model().slots.map { it.id }, index, offset)
        }
        try {
            awaitLayout("Both date headers must be laid out") {
                views().count { it.tag?.toString()?.startsWith("header:") == true && it.layout != null } == 2
            }
            var initialInsets = emptyList<Int>()
            runOnDeviceMain { initialInsets = headingInsets() }
            update(job)
            val pending = readout(job, percent(0f))
            var pendingWrites = 0
            var labels = emptyMap<String, TextView>()
            var finished = emptyMap<String, Button>()
            var delegates = emptyMap<String, View.AccessibilityDelegate>()
            val writes = mutableMapOf<String, Int>()
            runOnDeviceMain {
                assertEquals(0, checkNotNull(window.libraryViewport).scrollY)
                val prefixInsets = headingInsets()
                if (initialInsets.first() != dp(8) || prefixInsets.first() != dp(28) ||
                    initialInsets.last() != prefixInsets.last())
                    gaps += "Measured header text insets $initialInsets -> $prefixInsets, expected ${dp(8)} -> ${dp(28)} on first header only"
                pending.doAfterTextChanged { pendingWrites++ }
                labels = views().filter { it.tag is String && it !is Button }.associateBy { it.tag as String }
                assertSame(pending, labels.getValue(jobId))
                finished = views().filterIsInstance<Button>().filter { it.text.startsWith("Track ") }
                    .associateBy { it.text.toString().substringBefore('\n') }
                assertTrue(finished.size >= 3)
                delegates = finished.mapValues { (name, row) ->
                    row.doAfterTextChanged { writes[name] = (writes[name] ?: 0) + 1 }
                    checkNotNull(row.accessibilityDelegate)
                }
            }
            repeat(30) { n ->
                val sample = (n + 1) / 31f
                update(job.copy(progress = sample))
                assertSame("Progress replaced the pending text owner", pending, readout(job, percent(sample)))
                runOnDeviceMain {
                    val mounted = views().filterIsInstance<Button>().filter { it.text.startsWith("Track ") }
                        .associateBy { it.text.toString().substringBefore('\n') }
                    assertEquals(finished.keys, mounted.keys)
                    val liveText = views().filter { it.tag is String && it !is Button }.associateBy { it.tag as String }
                    assertEquals(labels.keys, liveText.keys)
                    labels.forEach { (id, view) -> assertSame(id, view, liveText[id]) }
                    for ((name, row) in mounted) {
                        assertSame(finished.getValue(name), row)
                        assertSame(delegates.getValue(name), row.accessibilityDelegate)
                    }
                }
            }
            fun writesAfterPlayback(index: Int): Map<String, Int> {
                runOnDeviceMain {
                    writes.clear()
                    transport.value = RecordingPlaybackState(recording = catalog[index], prepared = true, playing = true)
                }
                awaitLayout("Missing playback caption for $index") {
                    finished.getValue(catalog[index].displayName).text.contains(activity.getString(R.string.recording_playback_playing))
                }
                var observed = emptyMap<String, Int>()
                runOnDeviceMain { observed = writes.toMap() }
                return observed
            }
            runOnDeviceMain {
                if (pendingWrites != 30) gaps += "30 percentage changes wrote pending text $pendingWrites times"
                if (writes.isNotEmpty()) gaps += "Progress rewrote finished text $writes"
            }
            val firstName = catalog[0].displayName
            val nextName = catalog[1].displayName
            val playing = writesAfterPlayback(0)
            if (playing != mapOf(firstName to 1)) gaps += "Playback start text writes $playing"
            val switched = writesAfterPlayback(1)
            if (switched != mapOf(firstName to 1, nextName to 1)) gaps += "Playback switch text writes $switched"
            val renamed = job.copy(displayName = "Updated pending title", progress = .98f)
            update(renamed)
            readout(renamed, percent(.98f))
            val reported = renamed.copy(error = "Waiting for storage")
            val reporting = activity.getString(R.string.save_job_progress, "Waiting for storage", 98)
            update(reported)
            readout(reported, reporting)
            val recovering = reported.copy(phase = SavePhase.RECOVERING)
            update(recovering)
            readout(recovering, reporting)
            val failure = renamed.copy(phase = SavePhase.FAILED, error = "Save failed")
            update(failure)
            val failed = readout(failure, "Save failed")
            awaitLayout("Retry did not mount after failure") { tagged("save-jobs-retry") is Button }
            lateinit var retry: Button
            runOnDeviceMain {
                retry = checkNotNull(tagged("save-jobs-retry")) as Button
                val node = retry.createAccessibilityNodeInfo()
                try { assertTrue(node.isVisibleToUser && node.isClickable && node.isEnabled) } finally { node.recycle() }
            }
            // Place a partially visible recording beyond the entire initial hydrated window.
            var away = 0
            lateinit var anchorId: String
            runOnDeviceMain {
                val current = model()
                away = (current.endExclusive + current.slots.lastIndex) / 2
                assertTrue(away >= current.endExclusive)
                assertEquals("library-recording", current.slots[away].kind)
                anchorId = current.slots[away].id
            }
            scroll(away, 11)
            awaitLayout("Scrolled viewport retained the pending text or first recording") {
                val rows = model().slots.map { it.id }
                window.viewportPosition("library", rows)?.contentEquals(intArrayOf(away, 11)) == true &&
                    model().first > 1 && tagged(jobId) == null && !finished.getValue(firstName).isAttachedToWindow
            }
            runOnDeviceMain {
                assertFalse(failed.isAttachedToWindow && failed.tag == jobId)
                assertFalse(retry.isAttachedToWindow && retry.tag == "save-jobs-retry")
                val retired = finished.getValue(firstName)
                assertFalse(retired.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
                assertTrue(dispatches.isEmpty())
            }
            // Drop Retry while away. One prefix slot disappears above the partially visible row.
            val latest = .09f
            update(job.copy(progress = latest))
            awaitLayout("Retry removal moved the measured recording anchor") {
                val ids = model().slots.map { it.id }
                ids.indexOf(anchorId) == away - 1 &&
                    window.viewportPosition("library", ids)?.contentEquals(intArrayOf(away - 1, 11)) == true && tagged(jobId) == null
            }
            scroll(0, 0)
            readout(job, percent(latest))
            runOnDeviceMain {
                assertNull(tagged("save-jobs-retry"))
                val current = views().filterIsInstance<Button>().single { it.text.toString().substringBefore('\n') == firstName }
                val node = current.createAccessibilityNodeInfo()
                try {
                    assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SELECT })
                } finally { node.recycle() }
                DurableSaveJobs.remove(job.id)
            }
            awaitLayout("Removed job still owns a text node or date headers still need layout") {
                tagged(jobId) == null && model().slots.none { it.id == jobId } &&
                    window.libraryViewport?.isLayoutRequested == false &&
                    views().count { it.tag?.toString()?.startsWith("header:") == true && it.layout != null } == 2
            }
            runOnDeviceMain {
                assertEquals(initialInsets, headingInsets())
                assertTrue(dispatches.isEmpty())
            }
            assertTrue(gaps.joinToString("\n"), gaps.isEmpty())
        } finally {
            runOnDeviceMain { DurableSaveJobs.remove(job.id) }
        }
    }

    @Test fun keyedReopenRevealAttachesOffscreenControlsAndExistingCancellationStopsLaterJump() {
        for (interrupt in Interrupt.values()) withMount {
            val target = catalog[80]
            lateinit var rowId: String
            lateinit var slots: List<NativeLibrarySlot>
            lateinit var range: NativeLibraryRangeView
            var revision = 0L
            var scansBefore = 0
            var startRevision = 0L
            fun userScroll() {
                val viewport = checkNotNull(window.libraryViewport)
                assertTrue(viewport.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            }
            fun visible(view: View) = view.isAttachedToWindow && view.getGlobalVisibleRect(Rect())
            awaitLayout("Initial top window did not settle") {
                val current = presented?.libraryWindow ?: return@awaitLayout false
                current.slots.size == 102 && window.libraryViewport?.height?.let { it > 0 } == true &&
                    current.endExclusive < 82
            }
            val proof = CompletableDeferred<List<RecordingEntity>>()
            runOnDeviceMain {
                val current = model()
                // Two date headers precede track 80.
                rowId = current.slots[82].id
                assertFalse(checkNotNull(presented).items.any { it.id == rowId })
                screen.stop()
                startRevision = RecordingPlayback.startRequestRevision
                gate = proof
                transport.value = RecordingPlaybackState(recording = target, playing = true, prepared = true,
                    wantsPlayback = true, positionMillis = 400, durationMillis = 2000)
                screen.start()
            }
            awaitLayout("Opening playback did not pin its physical range") {
                val page = presented ?: return@awaitLayout false
                val id = page.items.singleOrNull { it.kind == "library-range" }?.id
                val mounted = id?.let { window.libraryViewport?.findViewWithTag<NativeLibraryRangeView>(it) }
                if (mounted != null && mounted.height > 0 && mounted.isAttachedToWindow) range = mounted
                mounted != null && mounted.isAttachedToWindow && mounted.height > 0
            }
            runOnDeviceMain {
                val waiting = checkNotNull(presented)
                slots = model().slots
                revision = model().revision
                scansBefore = scans
                assertEquals(target.displayName, waiting.items.single { it.id.endsWith(".name") }.label)
                assertEquals(82, model().itemRows[range.tag as String])
                assertNull(waiting.detailTarget)
                assertFalse(visible(range))
                assertTrue(placements.isEmpty())
                assertTrue(starts.isEmpty())
                assertFalse(RecordingPlayback.hasPendingStart())
                if (interrupt == Interrupt.BEFORE_PROOF) userScroll()
            }
            if (interrupt == Interrupt.BEFORE_PROOF) awaitLayout("User scroll did not leave the origin") {
                checkNotNull(window.libraryViewport).scrollY > 0
            }
            runOnDeviceMain {
                proof.complete(catalog)
                if (interrupt == Interrupt.BEFORE_PLACEMENT) {
                    // Issue the keyed restore through the real host, then interrupt on this
                    // same main-loop turn before its posted measurement/scroll can execute.
                    present()
                    val issued = placements.single()
                    assertTrue(issued.active)
                    userScroll()
                    assertFalse(issued.active)
                }
            }
            awaitLayout("Verified Library page did not publish") {
                val page = presented ?: return@awaitLayout false
                page.detailTarget?.mode == LibraryDetailMode.PLAYBACK && page.editorsReady
            }
            // Allow both the posted viewport restore and the detail pre-draw placement to run.
            val frames = CountDownLatch(1)
            runOnDeviceMain { frame.postOnAnimation { frame.postOnAnimation { frame.postOnAnimation { frames.countDown() } } } }
            assertTrue("Library frames stalled", frames.await(5, TimeUnit.SECONDS))
            if (interrupt == Interrupt.NONE) awaitLayout("Keyed reveal did not bring the mounted range into view") {
                visible(range) && 82 in model().first until model().endExclusive
            }
            runOnDeviceMain {
                val ready = checkNotNull(presented)
                assertSame(slots, model().slots)
                assertEquals(revision, model().revision)
                assertEquals(scansBefore, scans)
                val id = ready.items.single { it.kind == "library-range" }.id
                assertSame(range, checkNotNull(window.libraryViewport).findViewWithTag<View>(id))
                assertEquals(if (interrupt == Interrupt.BEFORE_PROOF) emptyList() else listOf(rowId), placements.map { it.rowId })
                assertTrue(placements.none { it.active })
                assertEquals(interrupt.name, interrupt == Interrupt.NONE, visible(range))
                if (interrupt != Interrupt.NONE) assertTrue(model().endExclusive <= 82)
                else assertTrue(82 in model().first until model().endExclusive)
                assertTrue(ready.items.single { it.id.endsWith(".play") }.enabled)
                assertTrue(starts.isEmpty())
                assertEquals("Automatic reopen issued a new playback start", startRevision, RecordingPlayback.startRequestRevision)
                assertFalse(RecordingPlayback.hasPendingStart())
            }
        }
    }
}
