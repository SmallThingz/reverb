package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.NativeLibraryRevealPlacement
import app.smallthingz.nativecomponents.reverb.NativeLibrarySlot
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindowHost

import app.smallthingz.nativecomponents.reverb.LibraryDetailMode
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

        // Set only by the opt-in progress fixture. No additional presentation or posted callback.
        var samplePage: ((NativePage) -> Boolean)? = null
        var recordPresent: ((NativePage, Long, Long) -> Unit)? = null

        fun present() {
            val page = screen.page()
            if (samplePage?.invoke(page) == true) {
                val wall = SystemClock.elapsedRealtimeNanos()
                val cpu = android.os.Debug.threadCpuTimeNanos()
                window.present("library", page)
                val cpuEnd = android.os.Debug.threadCpuTimeNanos()
                val wallEnd = SystemClock.elapsedRealtimeNanos()
                check(cpu >= 0L && cpuEnd >= cpu && wallEnd >= wall)
                requireNotNull(recordPresent)(page, cpuEnd - cpu, wallEnd - wall)
            } else window.present("library", page)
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

    private fun headerDigest(width: Int, height: Int, draw: (android.graphics.Canvas) -> Unit): String {
        require(width in 1..8192 && height in 1..2048)
        val image = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            draw(android.graphics.Canvas(image))
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val scan = IntArray(width)
            val bytes = java.nio.ByteBuffer.allocate(width * 4)
            var ink = false
            var clear = false
            for (y in 0 until height) {
                image.getPixels(scan, 0, width, 0, y, width, 1)
                bytes.clear()
                for (pixel in scan) {
                    ink = ink || (pixel ushr 24) != 0
                    clear = clear || pixel == 0
                    bytes.putInt(pixel)
                }
                md.update(bytes.array())
            }
            check(ink && clear)
            return md.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
        } finally { image.recycle() }
    }

    @Test fun reportIsolatedCatalogDateHeadersFromSyntheticRows() = withMount {
        fun leaves(v: View): Sequence<TextView> = sequence {
            if (v is TextView) yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(leaves(v.getChildAt(i)))
        }
        awaitLayout("two attached measured date labels") {
            window.libraryViewport?.let { vp -> leaves(vp).count {
                it.tag?.toString()?.startsWith("header:") == true && it.isAttachedToWindow &&
                    it.layout != null && !it.isLayoutRequested && it.width > 0 && it.height > 0
            } == 2 } == true
        }
        runOnDeviceMain {
            val vp = requireNotNull(window.libraryViewport)
            val host = NativeReverbWindow::class.java.getDeclaredField("catalog").apply { isAccessible = true }
                .get(window) as NativeLibraryWindowHost
            fun xy(v: View) = IntArray(2).also(v::getLocationInWindow)
            val origin = xy(vp)
            val slots = model().slots
            val headers = slots.indices.filter { slots[it].kind == "heading" }
            check(headers.size == 2 && headers.first() == 0 && vp.scrollY == 0)
            val res = vp.resources
            val cfg = res.configuration
            val inset = (16 * res.displayMetrics.density).roundToInt()
            val width = vp.width - inset * 2
            for (i in headers) {
                val id = slots[i].id
                val label = leaves(vp).single { it.tag == id }
                check(label.isAttachedToWindow && label.isShown && !label.isLayoutRequested)
                val text = label.text.toString()
                check(text.isNotBlank() && presented!!.items.single { it.id == id }.label == text)
                val y = requireNotNull(host.revealY(id))
                val extent = requireNotNull(host.revealY(slots[i + 1].id)) - y
                val pos = xy(label)
                val x = pos[0] - origin[0] - inset
                val top = pos[1] - origin[1] + vp.scrollY - vp.paddingTop - y
                check(x >= 0 && top >= 0 && x + label.width <= width && top + label.height <= extent)
                val hash = headerDigest(width, extent) { c -> c.translate(x.toFloat(), top.toFloat()); label.draw(c) }
                val record = org.json.JSONObject().put("schema","reverb.libraryDateHeader.softwareArgb32be.v1")
                    .put("case",if(i == 0) "first" else "later").put("label",text)
                    .put("api",android.os.Build.VERSION.SDK_INT).put("build",android.os.Build.FINGERPRINT)
                    .put("densityDpi",cfg.densityDpi).put("fontScale",cfg.fontScale.toDouble())
                    .put("localeTags",cfg.locales.toLanguageTags()).put("direction",if(label.layoutDirection == View.LAYOUT_DIRECTION_RTL) "RTL" else "LTR")
                    .put("dark",(cfg.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES)
                    .put("contentWidthPx",width).put("slotHeightPx",extent).put("baseline",top + label.baseline)
                    .put("labelRect",org.json.JSONArray(listOf(x,top,x + label.width,top + label.height))).put("rowSha256",hash)
                android.util.Log.i("LibraryDateHeaderPair",record.toString())
            }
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
            val dateIndices = slots.indices.filter { slots[it].kind == "heading" && slots[it].id.startsWith("header:") }
            assertEquals(2, dateIndices.size)
            val inset = (16 * activity.resources.displayMetrics.density).roundToInt()
            val originX = IntArray(2).also(viewport::getLocationOnScreen)[0]
            return dateIndices.map { index ->
                val slot = slots[index]
                val heading = checkNotNull(tagged(slot.id))
                val label = slot.id.removePrefix("header:")
                assertEquals(label, heading.text.toString())
                assertTrue(heading.isAttachedToWindow && heading.isAccessibilityHeading)
                assertFalse(heading.isClickable)
                val metrics = heading.resources.displayMetrics
                val ref = TextView(heading.context).apply {
                    text = label
                    layoutDirection = viewport.layoutDirection
                    // LabelLarge has the same 14/20sp, 600, default face and proportional
                    // edge trim. The released date label overrides only tracking to .04sp.
                    reverbTypography.bindRole(this, 8)
                    letterSpacing = android.util.TypedValue.applyDimension(
                        android.util.TypedValue.COMPLEX_UNIT_SP, .04f, metrics) / textSize
                    measure(View.MeasureSpec.makeMeasureSpec((viewport.width - 2 * inset).coerceAtLeast(0),
                        View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                }
                assertEquals(ref.textSize, heading.textSize, .01f)
                assertEquals(ref.letterSpacing, heading.letterSpacing, .0001f)
                assertEquals(600, heading.typeface.weight)
                assertFalse(heading.includeFontPadding)
                val night = heading.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                assertEquals(org.smallthingz.ui.NativeSurfaceMaterial.color(heading.context, night,
                    org.smallthingz.ui.NativeSurfaceMaterial.MUTED_INK), heading.currentTextColor)
                assertEquals(ref.measuredWidth, heading.width)
                assertEquals(ref.measuredHeight, heading.height)
                val x = IntArray(2).also(heading::getLocationOnScreen)[0] - originX
                assertEquals(inset, if (viewport.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                    viewport.width - x - heading.width else x)
                val top = screenY(heading) - screenY(viewport) + viewport.scrollY - viewport.paddingTop
                val slotY = checkNotNull(geometry.revealY(slot.id))
                val nextY = checkNotNull(geometry.revealY(slots[index + 1].id))
                assertEquals((8 * metrics.density).roundToInt(), nextY - (top + heading.height))
                top - slotY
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
                assertEquals(listOf(dp(8), dp(28)), initialInsets)
                assertEquals(listOf(dp(28), dp(28)), prefixInsets)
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
            val run = InstrumentationRegistry.getArguments().getString("reverbPresentRun")
            fun record(page: NativePage, cpu: Long, wall: Long): org.json.JSONObject {
                val cfg = frame.resources.configuration
                fun bare(it: NativeItem) = it.value.isEmpty() ||
                    it.kind == "edit" || it.kind == "blob" || it.kind == "library-range"
                return org.json.JSONObject()
                    .put("run", run).put("build", android.os.Build.FINGERPRINT)
                    .put("api", android.os.Build.VERSION.SDK_INT).put("abi", android.os.Build.SUPPORTED_ABIS[0])
                    .put("widthPx", frame.width).put("heightPx", frame.height)
                    .put("densityDpi", cfg.densityDpi).put("fontScale", cfg.fontScale.toDouble())
                    .put("localeTags", cfg.locales.toLanguageTags()).put("direction", frame.layoutDirection)
                    .put("uiMode", cfg.uiMode)
                    .put("items", page.items.size)
                    .put("bareNonempty", page.items.count { bare(it) && it.label.isNotEmpty() })
                    .put("composite", page.items.count { !bare(it) })
                    .put("declaredChoices", page.items.count { it.kind == "choice" || it.kind == "toggle" })
                    .put("cpuNs", cpu).put("wallNs", wall)
            }
            var measured = 0
            if (!run.isNullOrBlank()) runOnDeviceMain {
                val expected = (1..30).map { percent(it / 31f) }
                check(expected.distinct().size == 30)
                fun value(page: NativePage?) = page?.items?.singleOrNull { it.id == jobId }?.value
                samplePage = { page ->
                    measured < expected.size && value(page) == expected[measured] &&
                        value(presented) != expected[measured]
                }
                recordPresent = { page, cpu, wall ->
                    val frameNumber = ++measured
                    val row = record(page, cpu, wall).put("schema", "reverb.libraryPresent.v1")
                        .put("frame", frameNumber).put("percent", ((frameNumber / 31f) * 100).toInt())
                    android.util.Log.i("LibraryPresentPair", row.toString())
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
            if (!run.isNullOrBlank()) runOnDeviceMain {
                samplePage = null
                recordPresent = null
                assertEquals(30, measured)
            }
            // These two caption changes affect what the user sees, not just the transparent Button text.
            fun mountedSubtitle(name: String): String? {
                val plane = finished.getValue(name).parent as ViewGroup
                val face = (0 until plane.childCount).asSequence().map(plane::getChildAt)
                    .filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>()
                    .singleOrNull { (it.getChildAt(0) as TextView).text.toString() == name && it.isShown }
                return (face?.getChildAt(1) as? TextView)?.text?.toString()
            }
            lateinit var idleSubtitles: List<String>
            runOnDeviceMain {
                idleSubtitles = catalog.take(2).map { checkNotNull(mountedSubtitle(it.displayName)) }
            }
            fun writesAfterPlayback(index: Int): Map<String, Int> {
                var sampledFull = false
                runOnDeviceMain {
                    if (!run.isNullOrBlank()) {
                        val name = catalog[index].displayName
                        val prefix = activity.getString(R.string.recording_playback_playing) + " · "
                        val field = NativeReverbWindow::class.java.getDeclaredField("packet").apply { isAccessible = true }
                        val before = field.get(window) as ByteArray
                        fun caption(page: NativePage?, title: String) = page?.items?.singleOrNull {
                            it.kind == "library-recording" && it.label == title
                        }?.value
                        val idle = requireNotNull(caption(presented, name))
                        check(!idle.startsWith(prefix))
                        val first = catalog[0].displayName
                        val prior = requireNotNull(caption(presented, first))
                        if (index == 1) check(prior.startsWith(prefix))
                        samplePage = { page ->
                            val match = caption(page, name) == prefix + idle &&
                                (index == 0 || caption(page, first) == prior.removePrefix(prefix))
                            if (match) {
                                val vp = requireNotNull(window.libraryViewport)
                                check(vp.isShown && vp.isAttachedToWindow && vp.isLaidOut && vp.width > 0 && vp.height > 0)
                                check(field.get(window) === before)
                            }
                            match
                        }
                        recordPresent = { page, cpu, wall ->
                            val after = field.get(window) as ByteArray
                            check(after !== before && !after.contentEquals(before))
                            sampledFull = true
                            samplePage = null
                            recordPresent = null
                            val row = record(page, cpu, wall).put("schema", "reverb.libraryFullPresent.v1")
                                .put("case", if (index == 0) "playbackFirst" else "playbackSwitch")
                            android.util.Log.i("LibraryFullPresentPair", row.toString())
                        }
                    }
                    writes.clear()
                    transport.value = RecordingPlaybackState(recording = catalog[index], prepared = true, playing = true)
                }
                awaitLayout("Missing playback caption for $index") {
                    val playingLabel = activity.getString(R.string.recording_playback_playing)
                    finished.getValue(catalog[index].displayName).text.contains(playingLabel) &&
                        (0..1).all { i ->
                            val expected = if (i == index) activity.getString(R.string.native_library_row_playing_details,
                                idleSubtitles[i]) else idleSubtitles[i]
                            mountedSubtitle(catalog[i].displayName) == expected
                        }
                }
                var observed = emptyMap<String, Int>()
                runOnDeviceMain {
                    if (!run.isNullOrBlank()) check(sampledFull)
                    observed = writes.toMap()
                }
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
            if (android.os.Build.VERSION.SDK_INT >= 30) runOnDeviceMain {
                val playing = activity.getString(R.string.native_library_row_playing)
                val active = finished.getValue(nextName)
                val former = finished.getValue(firstName)
                val page = requireNotNull(presented)
                val item = page.items.single { it.kind == "library-recording" && it.label == nextName }
                val summary = requireNotNull(item.recordingSummary)
                assertEquals(playing, summary.playingDescription)
                assertNull(former.stateDescription)
                fun state(expected: String?) {
                    assertSame(active, views().filterIsInstance<Button>().single {
                        it.text.toString().substringBefore('\n') == nextName })
                    // The existing joined caption remains on the action, including on the untyped path.
                    assertEquals(nextName + "\n" + item.value, active.text.toString())
                    assertEquals(expected, active.stateDescription?.toString())
                    val node = active.createAccessibilityNodeInfo()
                    try { assertEquals(expected, node.stateDescription?.toString()) } finally { node.recycle() }
                }
                fun publish(row: NativeItem) = window.present("library",
                    page.copy(items = page.items.map { if (it.id == item.id) row else it }))
                state(playing)
                val plain = item.copy(recordingSummary = null)
                publish(plain)
                state(null)
                val previous = "fixture pre-existing state"
                val external = "fixture external replacement"
                try {
                    active.stateDescription = previous
                    val disabled = item.copy(enabled = false)
                    publish(disabled)
                    assertFalse(active.isEnabled)
                    state(playing)
                    publish(disabled.copy(recordingSummary = summary.copy(playingDescription = null)))
                    state(previous)
                    publish(disabled)
                    state(playing)
                    active.stateDescription = external
                    publish(plain)
                    state(external)
                } finally {
                    active.stateDescription = null
                    window.present("library", page)
                }
                state(playing)
            }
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

    @Test fun joinedCatalogFacesFollowDayEdgesWhileOnlyTheMiddleRowIsSelected() = withMount {
        fun descendants(v: View): Sequence<View> = sequence {
            yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(descendants(v.getChildAt(i)))
        }
        // Read neighbors from the published full catalog, never infer a group from attached Views.
        fun group(selected: Boolean): List<Pair<Button, app.smallthingz.nativecomponents.reverb.RecordingSummary>>? {
            val vp = window.libraryViewport ?: return null
            val page = presented ?: return null
            val catalogWindow = page.libraryWindow ?: return null
            val slots = catalogWindow.slots
            val head = slots.indexOfFirst { it.kind == "heading" }
            if (head < 0 || head + 4 >= slots.size || slots[head + 4].kind != "heading") return null
            val mounted = descendants(vp).toList()
            return (1..3).map { n ->
                val slot = slots[head + n]
                if (slot.kind != "library-recording" || catalogWindow.itemRows[slot.id] != head + n) return null
                val item = page.items.singleOrNull { it.id == slot.id } ?: return null
                val marked = selected && n == 2
                if (item.kind != (if (marked) "library-recording-selected" else "library-recording") ||
                    item.recordingSummary == null) return null
                val button = mounted.filterIsInstance<Button>().singleOrNull {
                    it.text.toString().substringBefore('\n') == item.label } ?: return null
                val face = mounted.filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>().singleOrNull {
                    it.parent === button.parent && it.width > 0 && it.height > 0 && !it.isLayoutRequested &&
                        it.left == button.left && it.top == button.top && it.right == button.right && it.bottom == button.bottom
                } ?: return null
                if (button.isSelected != marked || !face.isShown) return null
                button to face
            }
        }
        fun probes(v: View): List<Int> {
            // Face only. Top/bottom corners discriminate caps. Top center samples the 1px
            // join; 4dp below it is still in the empty top padding (not text or disc).
            val b = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
            fun at(x: Int, y: Int): Int {
                b.eraseColor(0)
                val canvas = android.graphics.Canvas(b)
                canvas.translate(-x.toFloat(), -y.toFloat())
                v.draw(canvas)
                return b.getPixel(0, 0)
            }
            // Inside the disc, outside the 24dp glyph; detect premature selection tint as well as card fill.
            val fromStart = (19 * v.resources.displayMetrics.density).roundToInt()
            val discX = if (v.layoutDirection == View.LAYOUT_DIRECTION_RTL) v.width - 1 - fromStart else fromStart
            return try { listOf(at(0,0), at(0,v.height-1), at(v.width/2,0),
                at(v.width/2,(4*v.resources.displayMetrics.density).roundToInt()), at(discX, v.height/2)) } finally { b.recycle() }
        }
        lateinit var middleFace: app.smallthingz.nativecomponents.reverb.RecordingSummary
        lateinit var leaves: List<TextView>
        fun checkIdentity(face: app.smallthingz.nativecomponents.reverb.RecordingSummary) {
            assertSame(middleFace, face)
            assertEquals(3, face.childCount)
            leaves.forEachIndexed { i, leaf -> assertSame(leaf, face.getChildAt(i)) }
        }
        lateinit var buttons: List<Button>
        lateinit var heights: List<Int>
        lateinit var idle: List<List<Int>>
        var interior: List<Int>? = null
        lateinit var middleId: String
        runOnDeviceMain { window.setDark(false) }
        awaitLayout("three mounted recording rows between actual date headers") { group(false) != null }
        runOnDeviceMain {
            val rows = requireNotNull(group(false))
            buttons = rows.map { it.first }; heights = rows.map { it.second.height }
            middleFace = rows[1].second
            assertEquals(3, middleFace.childCount)
            leaves = (0..2).map { middleFace.getChildAt(it) as TextView }
            assertEquals(rows[0].second.bottom, rows[1].second.top)
            assertEquals(rows[1].second.bottom, rows[2].second.top)
            idle = rows.map { probes(it.second) }
            assertEquals(0, idle[0][0]); assertNotEquals(0, idle[0][1])
            assertNotEquals(0, idle[1][0]); assertNotEquals(0, idle[1][1])
            assertNotEquals(0, idle[2][0]); assertEquals(0, idle[2][1])
            val slots = model().slots
            middleId = slots[slots.indexOfFirst { it.kind == "heading" } + 2].id
            screen.action(middleId, "select") // genuine mark toggle, never Open/Play
            // Main-loop invalidation posts the real placement; it cannot run on this stack.
            // Exercise just the production measurement entry with the *actual* new page.
            val next = screen.page()
            val index = next.items.indexOfFirst { it.id == middleId }
            assertEquals("library-recording-selected", next.items[index].kind)
            val plane = middleFace.parent as app.smallthingz.nativecomponents.reverb.RecordingSummaryPlane
            plane.stage(next.items)
            try {
                assertEquals(heights[1], app.smallthingz.nativecomponents.reverb.RecordingSummaryPlane.measure(
                    plane, index, middleId, middleFace.width, false, middleFace.layoutDirection == View.LAYOUT_DIRECTION_RTL))
                assertSame(plane, middleFace.parent)
                checkIdentity(middleFace)
                assertFalse(buttons[1].isSelected)
                assertEquals(idle[1], probes(middleFace))
            } finally { plane.stage(emptyList()) }
            // Publish the actual page before this main turn can deliver a Choreographer frame.
            present()
            assertTrue(buttons[1].isSelected)
            checkIdentity(middleFace)
            val scale = android.animation.ValueAnimator.getDurationScale()
            if (scale.isFinite() && scale > 0f) {
                assertTrue("retained visible selection must not snap", recordingSelectionRunning(middleFace))
                assertEquals(idle[1], probes(middleFace))
                // Controlled delivery, not a claim about display cadence. Consume each queued
                // registration before invoking the REAL owner. Leave its next frame scheduled.
                val callback = middleFace.javaClass.getDeclaredField("selectionMotion").run {
                    isAccessible = true; get(middleFace) as android.view.Choreographer.FrameCallback
                }
                val clock = callback.javaClass.getDeclaredField("clock").run {
                    isAccessible = true; get(callback) as app.smallthingz.nativecomponents.reverb.DisplayWaveformClock
                }
                val now = System.nanoTime()
                val half = (80_000_000.0 * scale).toLong()
                if (half in 1..1_000_000_000L) {
                    clock.remove(callback); callback.doFrame(now - half)
                    clock.remove(callback); callback.doFrame(now)
                    assertTrue(recordingSelectionRunning(middleFace))
                    interior = probes(middleFace)
                }
            } else assertFalse(recordingSelectionRunning(middleFace))
        }
        awaitRecordingPaint("selected middle endpoint") {
            group(true)?.get(1)?.second?.let { it === middleFace && !recordingSelectionRunning(it) } == true
        }
        runOnDeviceMain {
            val rows = requireNotNull(group(true))
            rows.forEachIndexed { n, (button, face) ->
                assertSame(buttons[n], button); assertEquals(heights[n], face.height)
                val actual = probes(face)
                if (n != 1) assertEquals(idle[n], actual) else {
                    checkIdentity(face)
                    assertNotEquals(idle[n][4], actual[4])
                    assertNotEquals(idle[n][3], actual[3])
                    interior?.let { mid ->
                        for (i in 3..4) {
                            assertNotEquals("still idle at half play time", idle[n][i], mid[i])
                            assertNotEquals("snapped at half play time", actual[i], mid[i])
                        }
                    }
                    // Light: .56 fill alpha 143; foreground grain <= round(143*.20).
                    // SRC_OVER produces alpha 143..156, before rounding tolerance. A neutral
                    // alpha-36 divider adds 14..16 here; neither a missing seam nor the
                    // alpha-122 selected outline can produce this top-center interval.
                    assertTrue(android.graphics.Color.alpha(actual[3]) in 142..157)
                    assertTrue(android.graphics.Color.alpha(actual[2]) in 158..172)
                }
            }
            val selectedPaint = probes(middleFace)
            screen.action(middleId, "select")
            present()
            assertFalse(buttons[1].isSelected)
            val scale = android.animation.ValueAnimator.getDurationScale()
            if (scale.isFinite() && scale > 0f) {
                assertTrue(recordingSelectionRunning(middleFace))
                assertEquals(selectedPaint, probes(middleFace))
            } else assertFalse(recordingSelectionRunning(middleFace))
        }
        awaitRecordingPaint("same middle face at restored idle endpoint") {
            group(false)?.get(1)?.second?.let { it === middleFace && !recordingSelectionRunning(it) } == true
        }
        runOnDeviceMain {
            requireNotNull(group(false)).forEachIndexed { n, (button, face) ->
                assertSame(buttons[n], button); assertEquals(heights[n], face.height)
                if (n == 1) checkIdentity(face)
                assertEquals(idle[n], probes(face))
            }
            assertTrue(starts.isEmpty() && dispatches.isEmpty())
        }
    }
}
