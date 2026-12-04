package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise pointer timers and native action tokens on Buttons actually allocated by the Rust window. */
@RunWith(AndroidJUnit4::class)
class NativeLibraryMountedIdentityGestureTest {
    @Test fun sameIdReplacementCancelsHeldTapAndFreshTapUsesReplacement() = checkGesture(false, true)
    @Test fun sameIdReplacementCancelsHeldLeadingLongPressAndFreshPressUsesReplacement() = checkGesture(true, true)
    @Test fun sameAssetMetadataRebindPreservesHeldTapAndLeadingLongPress() {
        checkGesture(false, false)
        checkGesture(true, false)
    }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private class Mount(val activity: ComponentActivity, deliver: Boolean) : AutoCloseable {
        val first = RecordingEntity("/gesture.wav", "Original.wav", "audio/wav", 1000, 2000, 8000,
            "PCM", RecordingStorageType.FILE, "/Music", "original")
        val other = first.copy(id = "/other.wav", displayName = "Other.wav", fileIdentity = "other")
        var catalog = listOf(first, other)
        var pending: CompletableDeferred<List<RecordingEntity>>? = null
        val delivered = mutableListOf<Pair<String, String>>()
        private val host = object : NativeScreenHost {
            override val activity = this@Mount.activity
            override fun invalidate() {}
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun navigate(route: String) = error(route)
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        }
        val screen = NativeLibraryScreen(host, knownRecordings = { catalog },
            refreshRecordings = { pending?.await() ?: catalog }, playbackState = MutableStateFlow(RecordingPlaybackState()))
        private val frame = FrameLayout(activity)
        val window = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { id, value ->
            delivered.add(id to value)
            if (deliver) screen.action(id, value)
            true
        }

        fun present() = screen.page().also { window.present("library", it) }

        fun start() {
            activity.setContentView(frame)
            screen.start()
            window.setStarted(true)
            present()
        }

        private fun buttons(view: View): Sequence<Button> = sequence {
            if (view is Button) yield(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(buttons(view.getChildAt(i)))
        }

        fun button(record: RecordingEntity) = buttons(checkNotNull(window.libraryViewport))
            .single { it.text.toString().substringBefore('\n') == record.displayName }

        override fun close() {
            try { screen.close() } finally { window.close() }
        }
    }

    private fun withMount(deliver: Boolean, block: Mount.() -> Unit) {
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        var opened: Mount? = null
        try {
            runOnDeviceMain { opened = Mount(activity, deliver).also { it.start() } }
            instrumentation.waitForIdleSync()
            checkNotNull(opened).block()
        } finally {
            runOnDeviceMain { try { opened?.close() } finally { activity.finish() } }
        }
    }

    @Test fun delayedReorderRetainsSelectedButtonAndRejectsRetiredClick() = withMount(true) {
        runOnDeviceMain {
            val old = present()
            val oldModel = checkNotNull(old.libraryWindow)
            val retained = button(other)
            val retired = button(first)
            val selectedId = old.items.single { it.label == other.displayName }.id
            val result = CompletableDeferred<List<RecordingEntity>>()
            pending = result
            screen.action("library.refresh", "")
            assertTrue(retained.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            present()
            assertTrue(retained.isSelected)
            val replacement = first.copy(fileIdentity = "replacement", displayName = "Replacement.wav")
            result.complete(listOf(other, replacement))
            val changed = present()
            assertNotEquals(oldModel.revision, checkNotNull(changed.libraryWindow).revision)
            assertSame(retained, button(other))
            assertTrue(retained.isSelected)
            assertFalse(retired.isAttachedToWindow)
            val fresh = button(replacement)
            assertNotSame(retired, fresh)
            assertFalse(fresh.isSelected)
            retired.performClick()
            assertEquals(listOf(selectedId to "select"), delivered)
            oldModel.request(oldModel.revision, 1, 2)
            assertEquals(changed, present())
            fresh.performClick()
            val selected = present().items.filter { it.kind == "library-recording-selected" }
            assertEquals(listOf(other.displayName, replacement.displayName), selected.map { it.label })
            assertEquals(listOf(selectedId to "select", selected.last().id to ""), delivered)
        }
    }

    private fun checkGesture(leading: Boolean, replace: Boolean) = withMount(false) {
        val next = first.copy(displayName = "Updated.wav", fileIdentity = if (replace) "replacement" else first.fileIdentity)
        var down = 0L
        fun touch(target: Button, action: Int) {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) down = now
            val x = when {
                !leading -> target.width / 2f
                target.layoutDirection == View.LAYOUT_DIRECTION_RTL -> target.width - 1f
                else -> 1f
            }
            val event = MotionEvent.obtain(down, now, action, x, target.height / 2f, 0)
            try {
                val consumed = target.dispatchTouchEvent(event)
                if (action == MotionEvent.ACTION_DOWN) assertTrue(consumed)
            } finally { event.recycle() }
        }
        fun finish(target: Button) {
            if (leading) SystemClock.sleep(ViewConfiguration.getTapTimeout().toLong() +
                ViewConfiguration.getLongPressTimeout() + 100)
            runOnDeviceMain { touch(target, MotionEvent.ACTION_UP) }
            instrumentation.waitForIdleSync()
        }
        lateinit var previous: Button
        lateinit var current: Button
        lateinit var newId: String
        runOnDeviceMain {
            previous = button(first)
            assertTrue(previous.isAttachedToWindow)
            touch(previous, MotionEvent.ACTION_DOWN)
            val oldId = screen.page().items.single { it.label == first.displayName }.id
            catalog = listOf(next, other)
            screen.action("library.refresh", "")
            val page = screen.page()
            newId = page.items.single { it.label == next.displayName }.id
            window.present("library", page)
            current = button(next)
            if (replace) {
                assertNotEquals(oldId, newId)
                assertNotSame(previous, current)
                assertFalse(previous.isAttachedToWindow)
            } else {
                assertEquals(oldId, newId)
                assertSame(previous, current)
            }
            assertTrue(current.isAttachedToWindow)
        }
        instrumentation.waitForIdleSync()
        finish(previous)
        if (replace) {
            runOnDeviceMain {
                assertTrue(delivered.isEmpty())
                touch(current, MotionEvent.ACTION_DOWN)
            }
            finish(current)
        }
        runOnDeviceMain { assertEquals(listOf(newId to if (leading) "select" else ""), delivered) }
    }
}
