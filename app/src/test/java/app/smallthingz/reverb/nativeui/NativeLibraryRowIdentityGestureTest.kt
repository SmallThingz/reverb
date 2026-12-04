package app.smallthingz.reverb.nativeui

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.FrameLayout
import app.smallthingz.reverb.LibraryScreenFixture
import app.smallthingz.reverb.NativeLibraryRecordingRows
import app.smallthingz.reverb.RecordingEntity
import app.smallthingz.reverb.RecordingPlaybackState
import app.smallthingz.reverb.sameRecordingActionTarget
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryRowIdentityGestureTest {
    @Test fun sameIdReplacementCancelsHeldTapAndFreshTapUsesReplacement() = exercise(false, true)

    @Test fun sameIdReplacementCancelsHeldLeadingLongPressAndFreshPressUsesReplacement() = exercise(true, true)

    @Test fun sameAssetMetadataRebindPreservesHeldTapAndLeadingLongPress() {
        exercise(false, false)
        exercise(true, false)
    }

    private fun exercise(leading: Boolean, replace: Boolean) = LibraryScreenFixture().use { f ->
        f.start()
        val original = f.a
        val next = original.copy(displayName = "Updated.wav", lastSeenAtMillis = 2L,
            fileIdentity = if (replace) "replacement" else original.fileIdentity)
        assertEquals(!replace, sameRecordingActionTarget(original, next))
        // Keep transport under test control so a successful activation only opens the inline editor.
        f.transport.value = RecordingPlaybackState(recording = next, playing = true, prepared = true)
        f.idle()
        val root = FrameLayout(f.owner.get())
        f.owner.get().setContentView(root)
        val button = Button(f.owner.get())
        root.addView(button)
        val rows = NativeLibraryRecordingRows()
        fun bind(target: Button, record: RecordingEntity): String {
            val item = f.row(record)
            target.text = item.label
            target.isEnabled = item.enabled
            target.setOnClickListener { f.screen.action(item.id, "") }
            rows.begin()
            rows.bind(target, item.id, false, "Select", 0x1f000000, f.screen::action)
            rows.end()
            root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 400, 100)
            target.layout(0, 0, 400, 100)
            assertTrue(target.isAttachedToWindow)
            assertEquals(record.displayName, target.text.toString())
            return item.id
        }
        val oldId = bind(button, original)
        var down = 0L
        fun touch(target: Button, action: Int) {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) down = now
            val event = MotionEvent.obtain(down, now, action, if (leading) 8f else 200f, 50f, 0)
            try {
                val handled = target.dispatchTouchEvent(event)
                if (action == MotionEvent.ACTION_DOWN) assertTrue(handled)
            } finally { event.recycle() }
        }
        fun finish(target: Button) {
            if (leading) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(
                ViewConfiguration.getTapTimeout().toLong() + ViewConfiguration.getLongPressTimeout() + 1))
            touch(target, MotionEvent.ACTION_UP)
            f.idle()
        }

        try {
            touch(button, MotionEvent.ACTION_DOWN)
            f.catalog = listOf(next, f.b)
            f.screen.action("library.refresh", "")
            f.idle()
            if (replace) {
                // Before the new page is presented, even a delivered old listener must fail closed.
                f.screen.action(oldId, if (leading) "select" else "")
                assertTrue(f.details.isEmpty())
                assertFalse(f.page().items.any { it.kind == "library-recording-selected" })
                val replacement = Button(f.owner.get())
                root.addView(replacement)
                assertNotEquals(oldId, bind(replacement, next))
                root.removeView(button)
                finish(button)
                assertTrue(f.details.isEmpty())
                assertFalse(f.page().items.any { it.kind == "library-recording-selected" })
                touch(replacement, MotionEvent.ACTION_DOWN)
                finish(replacement)
            } else {
                assertEquals(oldId, bind(button, next))
                assertSame(button, root.getChildAt(0))
                finish(button)
            }
            if (leading) {
                assertEquals(listOf(next.displayName), f.page().items.filter {
                    it.kind == "library-recording-selected"
                }.map { it.label })
                assertTrue(f.details.isEmpty())
            } else {
                assertEquals(listOf(next), f.details.single().waveformReads)
                assertFalse(f.page().items.any { it.kind == "library-recording-selected" })
            }
        } finally { rows.clear() }
    }
}
