package app.smallthingz.reverb

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.View.OnAttachStateChangeListener
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.LibraryAttachPlayback
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibraryAttachPlaybackTest {
    private class Row(c: Context) : View(c) {
        val listeners = ArrayList<OnAttachStateChangeListener>()
        var adds = 0
        var removes = 0
        var duringAdd: (() -> Unit)? = null
        override fun addOnAttachStateChangeListener(listener: OnAttachStateChangeListener) {
            super.addOnAttachStateChangeListener(listener)
            listeners.add(listener)
            adds++
            duringAdd?.also { duringAdd = null }?.invoke()
        }
        override fun removeOnAttachStateChangeListener(listener: OnAttachStateChangeListener) {
            assertTrue(listeners.remove(listener))
            removes++
            super.removeOnAttachStateChangeListener(listener)
        }
    }

    @Test fun realAttachmentAndStaleGrants() {
        Robolectric.buildActivity(Activity::class.java).use { ctl ->
            val activity = ctl.setup().visible().get()
            val root = FrameLayout(activity)
            activity.setContentView(root)
            val a = Row(activity)
            val b = Row(activity)
            val owner = LibraryAttachPlayback()
            var calls = 0
            owner.retire()
            owner.arm(a) { fail("retired same-view grant") }
            val stale = a.listeners.single()
            owner.arm(a) { calls++ }
            val live = a.listeners.single()
            stale.onViewAttachedToWindow(a)
            live.onViewAttachedToWindow(b)
            live.onViewDetachedFromWindow(a)
            assertEquals(0, calls)
            assertSame(live, a.listeners.single())
            root.addView(a)
            assertTrue(a.isAttachedToWindow)
            assertEquals(1, calls)
            live.onViewAttachedToWindow(a)
            root.removeView(a)
            root.addView(a)
            assertEquals(1, calls)
            owner.arm(a) { assertTrue(a.listeners.isEmpty()); calls++ }
            assertEquals(2, calls)
            owner.arm(b) { fail("retired before mounting") }
            owner.retire()
            owner.retire()
            root.addView(b)
            assertEquals(2, calls)
            assertEquals(a.adds, a.removes)
            assertEquals(b.adds, b.removes)
        }
    }

    @Test fun replacementDuringRegistrationAndTerminalFailure() {
        Robolectric.buildActivity(Activity::class.java).use { ctl ->
            val activity = ctl.setup().visible().get()
            val root = FrameLayout(activity)
            activity.setContentView(root)
            val a = Row(activity)
            val b = Row(activity)
            root.addView(a)
            val owner = LibraryAttachPlayback()
            val events = ArrayList<String>()
            a.duringAdd = { owner.arm(b) { events.add("replacement") } }
            owner.arm(a) { fail("synchronously replaced grant") }
            assertTrue(a.listeners.isEmpty())
            root.addView(b)
            assertEquals(listOf("replacement"), events)
            root.removeView(b)
            val expected = IllegalStateException("transport callback")
            try {
                owner.arm(a) {
                    assertTrue(a.listeners.isEmpty())
                    owner.arm(b) { events.add("after failure") }
                    throw expected
                }
                fail("callback exception swallowed")
            } catch (failure: IllegalStateException) { assertSame(expected, failure) }
            root.addView(b)
            assertEquals(listOf("replacement", "after failure"), events)
            assertEquals(a.adds, a.removes)
            assertEquals(b.adds, b.removes)
        }
    }
}
