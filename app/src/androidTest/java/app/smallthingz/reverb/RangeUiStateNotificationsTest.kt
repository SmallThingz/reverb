package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.PlaybackPositionAnchor
import app.smallthingz.nativecomponents.reverb.PlayerTime.nativeLibraryTimeInput

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RangeUiStateNotificationsTest {
    private lateinit var file: File
    private lateinit var row: RecordingEntity
    private lateinit var scenario: ActivityScenario<MainActivity>
    private lateinit var activity: MainActivity
    private lateinit var library: NativeLibraryScreen
    private lateinit var range: NativeLibraryRange
    private var onChanged: (NativeLibraryRange) -> Unit = {}

    private fun field(owner: Any, name: String) =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }

    @Before fun openEditor() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        file = File.createTempFile("range-notifications-", ".wav", context.cacheDir)
        val pcm = ByteArray(32_000)
        file.outputStream().use {
            it.write(PcmSampleFormat.PCM_16.wavEncoding.header(8000, 1, pcm.size.toLong()))
            it.write(pcm)
        }
        val recording = RecordingEntity(file.path, file.name, "audio/wav", 1, 2000, file.length(),
            "PCM", RecordingStorageType.FILE, context.cacheDir.path, resolveFileIdentity(file))
        row = recording.copy(waveformData = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS)),
            waveformRevision = recordingWaveformRevision(recording))
        scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { host ->
            activity = host
            val routes = field(host, "routes").get(host) as NativeRouteStack
            val owners = field(host, "owners").get(host) as Map<*, *>
            (owners[routes.current] as? NativeScreen<*>)?.stop()
            field(host, "routes").set(host, NativeRouteStack(false, listOf("home", "library")))
            library = MainActivity::class.java.getDeclaredMethod("owner", String::class.java)
                .apply { isAccessible = true }.invoke(host, "library") as NativeLibraryScreen
            val catalog: suspend (Context) -> List<RecordingEntity> = { listOf(row) }
            field(library, "knownRecordings").set(library, catalog)
            field(library, "refreshRecordings").set(library, catalog)
            // Observe the actual detail callback before forwarding to the Activity's frame scheduler.
            val open: (Context, RecordingEntity, String, CoroutineScope, () -> Unit, (Throwable) -> Unit) -> NativeLibraryDetail =
                { ctx, recordingRow, id, scope, changed, failed ->
                    lateinit var current: NativeLibraryRange
                    current = NativeLibraryRange(ctx, recordingRow, id, scope, {
                        onChanged(current)
                        changed()
                    }, failed)
                    current.also { range = it }
                }
            field(library, "openDetail").set(library, open)
            library.restoreState(Bundle().apply {
                putString("id", row.id)
                putString("identity", row.fileIdentity)
                putInt("type", row.storageType.storageCode.toInt())
                putLong("size", row.sizeBytes)
                putLong("duration", row.durationMillis)
                putString("mode", "trim")
                putInt("start", 0)
                putInt("end", 2000)
            })
            library.start()
        }
        awaitEditor(0)
    }

    @After fun closeEditor() {
        try {
            if (::scenario.isInitialized) {
                runOnDeviceMain { onChanged = {} }
                scenario.close()
            }
        } finally {
            if (::file.isInitialized) assertTrue(file.delete())
        }
    }

    private fun startItem() = activity.nativeScreenPage()?.items?.singleOrNull { it.id.endsWith(".start") }
    private fun editor(): EditText? = startItem()?.let { activity.window.decorView.findViewWithTag(it.id) }

    private fun awaitEditor(millis: Int) {
        val deadline = SystemClock.uptimeMillis() + 10_000L
        do {
            var ready = false
            runOnDeviceMain {
                ready = ::range.isInitialized && range.prepared && !range.loadingWaveform &&
                    activity.hasWindowFocus() && range.view.isAttachedToWindow && range.view.isShown &&
                    startItem()?.enabled == true && editor()?.isEnabled == true &&
                    startItem()?.trimBoundaryProgress?.currentMillis == millis &&
                    editor()?.text.toString() == nativeLibraryTimeInput(millis)
            }
            if (ready) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Library did not present the committed trim start at ${millis}ms")
    }

    // A barrier on the same window clock that MainActivity uses. It never drives a render itself.
    private fun awaitFrames(count: Int = 2) {
        val done = CountDownLatch(1)
        runOnDeviceMain {
            val root = activity.window.decorView
            var remaining = count
            root.postOnAnimation(object : Runnable {
                override fun run() {
                    if (--remaining == 0) done.countDown() else root.postOnAnimation(this)
                }
            })
        }
        assertTrue("Window frames stopped", done.await(10, TimeUnit.SECONDS))
    }

    @Test fun releasedNullPathReturnsExactStorageObjects() {
        val directory = File(file.parentFile, file.name + ".chunks")
        assertTrue(directory.mkdir())
        try {
            PersistentAudioChunkStore(directory, overwriteOldest = false).use { store ->
                store.configure(RetentionMode.SIZE, 512 * 1024L, 8000, 1)
                val pcm = ByteArray(32_000)
                assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
                ReverbService.TimelineSnapshot(checkNotNull(store.acquireRange(0.0, 2.0))).use { snapshot ->
                    runOnDeviceMain { checkHomeStorage(snapshot) }
                    assertEquals(1, snapshot.channelCount)
                }
            }
        } finally {
            assertTrue(directory.deleteRecursively())
        }
        runOnDeviceMain {
            val view = range.view
            val original = checkNotNull(startItem()).trimBoundaryProgress!!
            val model = activity.nativeScreenPage()!!.items.single { it.fineSeek != null }.fineSeek!!
            assertSame(row, range.row)
            assertSame(view, activity.window.decorView.findViewWithTag<NativeLibraryRangeView>(range.id))
            assertSame(range.fineSeekKey, model.interactionKey)
            repeat(3) {
                val page = library.page()
                assertSame(original.applyMillis, page.items.single { it.id.endsWith(".start") }.trimBoundaryProgress!!.applyMillis)
                assertSame(model, page.items.single { it.fineSeek != null }.fineSeek)
                assertSame(view, range.view)
            }
        }
    }

    private fun checkHomeStorage(snapshot: ReverbService.TimelineSnapshot) {
        val root = activity.findViewById<FrameLayout>(android.R.id.content)
        val layer = FrameLayout(activity)
        val commits = mutableListOf<Pair<Double, Double>>()
        lateinit var view: NativeLibraryRangeView
        val content = NativeHomeRangeContent(activity, snapshot) { start, end ->
            // The accessibility reader and the callback see the same synchronously committed endpoint.
            assertEquals(start.toFloat().toBits(), checkNotNull(view.createAccessibilityNodeInfo().rangeInfo).current.toBits())
            commits += start to end
        }
        root.addView(layer, FrameLayout.LayoutParams(320, 96))
        try {
            content.bind(.25, 1.75)
            RangeViewSlots.mount(layer, content.id, 0, 0, 320, 96)
            view = checkNotNull(layer.findViewWithTag(content.id))
            view.layout(0, 0, 320, 96)
            assertNull(content.onTargetSelected)
            assertSame(snapshot, field(content, "source").get(content))
            assertTrue(commits.isEmpty())
            val progress = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, .75f) }
            repeat(2) { assertTrue(view.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, progress)) }
            assertEquals(listOf(.75 to 1.75, .75 to 1.75), commits)
            assertSame(view, layer.findViewWithTag<NativeLibraryRangeView>(content.id))
            assertSame(snapshot, field(content, "source").get(content))
        } finally {
            try { content.close() } finally { root.removeView(layer) }
        }
    }

    @Test fun notificationReadsAlreadyCommittedStorageAndPreservesIdentity() = runOnDeviceMain {
        val observed = mutableListOf<Pair<Int, Int>>()
        val owner = range
        onChanged = {
            assertSame(owner, it)
            assertSame(row, it.row)
            observed += it.selectedStart to it.cursor
        }
        val apply = checkNotNull(startItem()?.trimBoundaryProgress).applyMillis
        assertTrue(apply(300))
        assertTrue(apply(300))
        assertTrue(apply(100))
        assertEquals(listOf(300 to 300, 300 to 300, 100 to 100), observed)

        // Equal text entered twice still replaces the retained draft. Read through the owner's
        // save hook inside the next real range notification, before any window frame can run.
        val id = checkNotNull(startItem()).id
        val first = String(charArrayOf('3', '0', '0'))
        val second = String(first.toCharArray())
        assertNotSame(first, second)
        val drafts = mutableListOf<String?>()
        onChanged = { drafts += library.saveState().getBundle("times")?.getString("start") }
        for (value in listOf(first, second, first)) {
            library.action(id, value)
            range.seek(100)
        }
        assertEquals(3, drafts.size)
        assertSame(first, drafts[0])
        assertSame(second, drafts[1])
        assertSame(first, drafts[2])
    }

    @Test fun primitiveAccessAndBoxedOrDestructuredWritesNotifyWithoutChangingValues() = runOnDeviceMain {
        val endpoint = checkNotNull(startItem()?.trimBoundaryProgress)
        val field = checkNotNull(editor())
        val seen = mutableListOf<Int>()
        onChanged = { seen += it.selectedStart }
        fun write(seconds: Float) = field.performAccessibilityAction(android.R.id.accessibilityActionSetProgress,
            Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, seconds) })
        assertFalse(write(Float.NaN))
        assertTrue(write(.125f))
        assertTrue(write(-0f))
        assertTrue(write(.375f))
        assertEquals(listOf(125, 0, 375), seen)
        seen.clear()
        val (_, _, _, apply) = endpoint
        assertTrue(apply(Int.MAX_VALUE))
        assertTrue(apply(Int.MIN_VALUE))
        assertTrue(apply(9))
        assertEquals(listOf(1950, 0, 9), seen)
        assertEquals(9, range.cursor)

        assertTrue(apply(0))
        seen.clear()
        val gesture = checkNotNull(range.beginFineSeek(1f))
        try {
            assertFalse(range.touchedPosition)
            assertTrue(gesture.commit(-.25f, .04f))
            assertTrue(range.touchedPosition)
            val stopped = field(range, "previewAnchor")
            val firstAnchor = checkNotNull(stopped.get(range) as PlaybackPositionAnchor?)
            assertEquals(0, firstAnchor.positionMillis)
            repeat(4) { assertTrue(gesture.commit(-.25f, .04f)) }
            assertTrue(gesture.shuttle(1f, .00025f))
            repeat(2) { assertTrue(gesture.commit(1f / 4096, .04f)) }
            assertSame(firstAnchor, stopped.get(range))
            assertEquals(listOf(0), seen)
            repeat(2) { assertTrue(gesture.commit(1f / 4096, .04f)) }
            assertEquals(listOf(0, 1), seen)
            assertEquals(1, range.cursor)
            range.boundary(false, 1800)
            assertEquals(1800, range.cursor)
            val afterTakeover = seen.toList()
            assertFalse(gesture.commit(.25f, .04f))
            assertFalse(gesture.finish())
            assertEquals(afterTakeover, seen)
        } finally {
            gesture.cancel()
        }
    }

    @Test fun manyImmediateWritesRenderLatestOnlyOnInheritedFrame() {
        val rendered = mutableListOf<String>()
        runOnDeviceMain {
            val field = checkNotNull(editor())
            field.doAfterTextChanged { rendered += it.toString() }
            val committed = mutableListOf<Int>()
            onChanged = { committed += it.start }
            val apply = checkNotNull(startItem()?.trimBoundaryProgress).applyMillis
            for (millis in listOf(100, 200, 300, 400)) assertTrue(apply(millis))
            assertEquals(listOf(100, 200, 300, 400), committed)
            assertEquals(400, range.start)
            assertEquals(0, startItem()?.trimBoundaryProgress?.currentMillis)
            assertTrue(rendered.isEmpty())
        }
        awaitEditor(400)
        awaitFrames()
        runOnDeviceMain { assertEquals(listOf(nativeLibraryTimeInput(400)), rendered) }
    }

    @Test fun pausedWindowRetainsPendingInvalidationUntilResume() {
        val snapshots = mutableListOf<Bundle>()
        val retiredBinds = mutableListOf<String>()
        runOnDeviceMain {
            checkNotNull(editor()).doAfterTextChanged { retiredBinds += it.toString() }
            val apply = checkNotNull(startItem()?.trimBoundaryProgress).applyMillis
            for (millis in listOf(100, 400)) {
                assertTrue(apply(millis))
                snapshots += library.saveState().also { assertEquals(millis, it.getInt("start")) }
            }
            // Stop the editor before its queued frame. On Android the stopped screen retains
            // its committed interval and disposes its physical controls.
            library.stop()
            assertTrue(retiredBinds.isEmpty())
        }
        scenario.moveToState(Lifecycle.State.CREATED)
        runOnDeviceMain {
            for (saved in snapshots) library.restoreState(saved)
            assertEquals(400, library.saveState().getInt("start"))
            assertNull(activity.nativeScreenPage())
            assertNull(range.view.parent)
            assertTrue(retiredBinds.isEmpty())
        }
        scenario.moveToState(Lifecycle.State.RESUMED)
        awaitEditor(400)
        runOnDeviceMain {
            assertTrue(retiredBinds.isEmpty())
            assertEquals(400, range.selectedStart)
        }
    }

    @Test fun mutationDuringBindSchedulesFollowingFrame() {
        val rendered = mutableListOf<String>()
        var crossedFrame = false
        var secondBindAfterFrame = false
        runOnDeviceMain {
            checkNotNull(editor()).doAfterTextChanged {
                rendered += it.toString()
                if (rendered.size == 1) {
                    Choreographer.getInstance().postFrameCallback { crossedFrame = true }
                    range.boundary(true, 400)
                } else secondBindAfterFrame = crossedFrame
            }
            range.boundary(true, 200)
        }
        awaitEditor(400)
        awaitFrames()
        runOnDeviceMain {
            assertEquals(listOf(200, 400).map(::nativeLibraryTimeInput), rendered)
            assertTrue(secondBindAfterFrame)
        }
    }

    @Test fun disposalRetiresPendingBindWithoutCancellingHost() {
        val rendered = mutableListOf<String>()
        runOnDeviceMain {
            val field = checkNotNull(editor())
            field.doAfterTextChanged { rendered += it.toString() }
            val apply = checkNotNull(startItem()?.trimBoundaryProgress).applyMillis
            assertTrue(apply(300))
            // Commit close in the same main-thread turn, before the queued range bind.
            assertTrue(library.back()) // Leave Trim.
            assertTrue(library.back()) // Dispose the expanded detail.
            assertNull(range.view.parent)
            assertFalse(apply(600))
        }
        awaitFrames()
        runOnDeviceMain {
            assertTrue(rendered.isEmpty())
            assertNull(startItem())
            assertEquals("library", activity.nativeScreenRoute())
            assertTrue(activity.lifecycleScope.isActive)
        }
    }
}
