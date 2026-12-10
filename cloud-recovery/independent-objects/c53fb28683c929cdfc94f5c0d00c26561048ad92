package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.FrameLayout
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeLibraryRangeGestureTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private lateinit var activity: ComponentActivity
    private lateinit var host: FrameLayout

    @Before fun openWindow() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        activity = instrumentation.startActivitySync(Intent(context, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val focused = CountDownLatch(1)
        runOnDeviceMain {
            host = FrameLayout(activity)
            activity.setContentView(host)
            if (host.hasWindowFocus()) focused.countDown() else {
                host.viewTreeObserver.addOnWindowFocusChangeListener(object : ViewTreeObserver.OnWindowFocusChangeListener {
                    override fun onWindowFocusChanged(hasFocus: Boolean) {
                        if (hasFocus) {
                            host.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                            focused.countDown()
                        }
                    }
                })
            }
        }
        assertTrue("Activity did not gain window focus", focused.await(10, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
    }

    @After fun closeWindow() = runOnDeviceMain {
        if (::activity.isInitialized) activity.finish()
    }

    private fun mount(range: NativeLibraryRange) {
        assertTrue(host.width > 0)
        host.addView(range.view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 64))
        range.view.layout(0, 0, host.width, 64)
        assertTrue(range.view.isAttachedToWindow && range.view.hasWindowFocus() && range.view.isShown)
    }

    private fun touch(range: NativeLibraryRange, action: Int, millis: Int) {
        val now = SystemClock.uptimeMillis()
        // Aim inside the millisecond bucket; trim maps physical pixels by truncation.
        val x = ((millis + 0.125) / range.duration).coerceIn(0.0, 1.0).toFloat() * range.view.width
        val event = MotionEvent.obtain(now, now, action, x, 10f, 0)
        try { range.view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun drag(range: NativeLibraryRange, down: Int, up: Int) {
        touch(range, MotionEvent.ACTION_DOWN, down)
        touch(range, MotionEvent.ACTION_UP, up)
    }

    private fun recording(path: String, duration: Int, bytes: Long, identity: String) =
        RecordingEntity(path, "clip.wav", "audio/wav", 1L, duration.toLong(), bytes, "PCM",
            RecordingStorageType.FILE, context.cacheDir.path, identity)

    @Test fun ordinaryReleaseRequiresTheOriginalLiveOwner() = runOnDeviceMain {
        val scope = MainScope()
        val row = recording("gesture-recording", 1000, 16044, "original")
        val range = NativeLibraryRange(activity, row, "gesture", scope, {}, { throw it })
        val service = RecordingPlaybackService()
        RecordingPlayback.attach(service)
        val idle = RecordingPlaybackState(recording = row, durationMillis = 1000, positionMillis = 175, generation = 14)
        fun publish(state: RecordingPlaybackState) {
            RecordingPlayback.publish(service, state)
            range.playback(state)
        }
        try {
            mount(range)
            publish(idle)
            touch(range, MotionEvent.ACTION_DOWN, 100)
            publish(idle.copy(generation = 15))
            val replacementOwner = checkNotNull(RecordingPlayback.acquireScrub(row))
            try {
                touch(range, MotionEvent.ACTION_UP, 800)
                assertTrue(RecordingPlayback.isScrubCurrent(row, replacementOwner))
            } finally {
                RecordingPlayback.finishScrub(replacementOwner)
            }
            assertFalse(range.touchedPosition)
            assertEquals(175, RecordingPlayback.state.value.positionMillis)

            touch(range, MotionEvent.ACTION_DOWN, 100)
            publish(idle.copy(recording = row.copy(fileIdentity = "replacement"), generation = 15))
            touch(range, MotionEvent.ACTION_UP, 800)
            assertFalse(range.touchedPosition)
            publish(idle.copy(generation = 16))
            touch(range, MotionEvent.ACTION_DOWN, 100)
            touch(range, MotionEvent.ACTION_CANCEL, 800)
            touch(range, MotionEvent.ACTION_UP, 800)
            assertFalse(range.touchedPosition)
            assertEquals(175, RecordingPlayback.state.value.positionMillis)

            touch(range, MotionEvent.ACTION_DOWN, 100)
            range.view.dispatchWindowVisibilityChanged(android.view.View.GONE)
            range.view.dispatchWindowVisibilityChanged(android.view.View.VISIBLE)
            touch(range, MotionEvent.ACTION_UP, 800)
            assertFalse(range.touchedPosition)

            drag(range, 100, 600)
            assertTrue(range.touchedPosition)
            assertEquals(600, RecordingPlayback.state.value.positionMillis)
            // Explicit time entry still works independently of a touch lease.
            range.seek(700)
            assertEquals(700, RecordingPlayback.state.value.positionMillis)
        } finally {
            range.close()
            scope.cancel()
            RecordingPlayback.publish(service, RecordingPlaybackState())
            RecordingPlayback.detach(service)
        }
    }

    private fun withPreparedTrim(duration: Int, checkRange: (NativeLibraryRange) -> Unit) {
        val file = File.createTempFile("range-gesture-", ".wav", context.cacheDir)
        val scope = MainScope()
        val ready = CountDownLatch(1)
        val error = AtomicReference<Throwable>()
        lateinit var range: NativeLibraryRange
        try {
            val bytes = ByteArray(duration * 16) // 8 kHz mono PCM16
            file.outputStream().use {
                it.write(buildWavHeaderBytes(8000, 1, PcmSampleFormat.PCM_16, bytes.size.toLong()))
                it.write(bytes)
            }
            val row = recording(file.path, duration, file.length(), resolveFileIdentity(file))
            runOnDeviceMain {
                range = NativeLibraryRange(activity, row, file.name, scope,
                    { if (range.prepared) ready.countDown() }, { error.set(it); ready.countDown() })
                mount(range)
                range.restoreTrim(0, duration)
            }
            assertTrue("real WAV preparation timed out", ready.await(10, TimeUnit.SECONDS))
            error.get()?.let { throw AssertionError(it) }
            runOnDeviceMain {
                assertTrue(range.prepared)
                assertEquals(duration, range.duration)
                checkRange(range)
            }
        } finally {
            runOnDeviceMain { range.close() }
            scope.cancel()
            file.delete()
        }
    }

    @Test fun trimBodyUsesActiveHandleAndPushesItsPartnerAtClipEdges() = withPreparedTrim(10000) { range ->
        fun interval(start: Int, end: Int) {
            assertEquals(start, range.start)
            assertEquals(end, range.end)
        }
        range.interval(1000, 8000)
        drag(range, 1001, 1250)
        interval(1250, 8000)
        drag(range, 7000, 8400) // Body near end, with start active.
        interval(8400, 8450)
        assertEquals(8400, range.cursor)
        range.interval(1000, 8000)
        drag(range, 7999, 7750)
        interval(1000, 7750)
        drag(range, 2000, 600) // Body near start, with end active.
        interval(550, 600)
        assertEquals(600, range.cursor)
        drag(range, 600, 0)
        interval(0, 50)
        drag(range, 0, 10000)
        interval(9950, 10000)
        drag(range, 10000, 9000)
        interval(8950, 9000)
    }

    @Test fun shortClipKeepsItsWholeDurationFromEitherHandle() = withPreparedTrim(31) { range ->
        drag(range, 0, 31)
        assertEquals(0, range.start)
        assertEquals(31, range.end)
        assertEquals(0, range.cursor)
        drag(range, 31, 0)
        assertEquals(0, range.start)
        assertEquals(31, range.end)
        assertEquals(31, range.cursor)
    }
}
