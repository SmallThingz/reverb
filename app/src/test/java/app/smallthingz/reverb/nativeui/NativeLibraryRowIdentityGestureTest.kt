package app.smallthingz.reverb.nativeui

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryRowIdentityGestureTest {
    @Test fun sameIdReplacementCancelsHeldTapAndFreshTapUsesReplacement() = exercise(false, true)

    @Test fun sameIdReplacementCancelsHeldLeadingLongPressAndFreshPressUsesReplacement() = exercise(true, true)

    @Test fun sameAssetMetadataRebindPreservesHeldTapAndLeadingLongPress() {
        exercise(false, false)
        exercise(true, false)
    }

    private fun exercise(leading: Boolean, replace: Boolean) = CatalogWindowFixture(2).use { mount ->
        val f = mount.library
        val (original, other) = f.catalog
        val next = original.copy(displayName = "Updated.wav", lastSeenAtMillis = 2L,
            fileIdentity = if (replace) "replacement" else original.fileIdentity)
        assertEquals(!replace, sameRecordingActionTarget(original, next))
        // Keep transport under test control so a successful activation only opens the inline editor.
        f.transport.value = RecordingPlaybackState(recording = next, playing = true, prepared = true)
        f.idle()
        mount.settle()
        fun mounted(record: RecordingEntity): Button = mount.children(mount.viewport)
            .filterIsInstance<Button>().single { it.text.toString().substringBefore('\n') == record.displayName }
            .also { assertTrue(it.isAttachedToWindow && it.width > 0 && it.height > 0) }
        val button = mounted(original)
        val oldId = f.row(original).id
        var down = 0L
        fun touch(target: Button, action: Int) {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) down = now
            val x = if (!leading) target.width / 2f else if (target.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                target.width - 1f else 1f
            val event = MotionEvent.obtain(down, now, action, x, target.height / 2f, 0)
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

        touch(button, MotionEvent.ACTION_DOWN)
        f.catalog = listOf(next, other)
        f.screen.action("library.refresh", "")
        f.idle()
        val nextId = f.row(next).id
        if (replace) {
            assertNotEquals(oldId, nextId)
            // The renderer still has the old page. Its real listener can deliver the old
            // token, but the screen must not resolve that token to the replacement asset.
            if (leading) assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            else assertTrue(button.performClick())
            f.idle()
            assertEquals(listOf(oldId), mount.actions)
            assertTrue(f.details.isEmpty())
            assertFalse(f.page().items.any { it.kind == "library-recording-selected" })
        } else {
            assertEquals(oldId, nextId)
        }

        mount.render()
        mount.layout()
        val current = mounted(next)
        if (replace) {
            assertNotSame(button, current)
            assertFalse(button.isAttachedToWindow)
            finish(button)
            assertEquals(listOf(oldId), mount.actions)
            assertTrue(f.details.isEmpty())
            assertFalse(f.page().items.any { it.kind == "library-recording-selected" })
            touch(current, MotionEvent.ACTION_DOWN)
        } else {
            assertSame(button, current)
        }
        finish(current)
        assertEquals(if (replace) listOf(oldId, nextId) else listOf(nextId), mount.actions)
        if (leading) {
            assertEquals(listOf(next.displayName), f.page().items.filter {
                it.kind == "library-recording-selected"
            }.map { it.label })
            assertTrue(f.details.isEmpty())
        } else {
            assertEquals(listOf(next), f.details.single().waveformReads)
            assertFalse(f.page().items.any { it.kind == "library-recording-selected" })
        }
    }
}
