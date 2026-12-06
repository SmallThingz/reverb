package app.smallthingz.reverb.nativeui

import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.reverb.InlineLibraryPlaybackFixture
import app.smallthingz.reverb.InlineRecordingPreviewShadow
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import app.smallthingz.reverb.NativeMotionEvents
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "421dpi")
class InlineWaveformHitTargetTest : InlineLibraryPlaybackFixture() {
    private val left = 80
    private val width = 922
    private val height = 337

    private inner class Scene(trim: Boolean = true, clipEnd: Int = width + 80) {
        val range = open(a)
        val root = FrameLayout(activity)
        val player = FrameLayout(activity)
        val input = NativeMotionEvents(root::dispatchTouchEvent)

        init {
            expectStart(a)
            if (trim) {
                action("trim")
                InlineRecordingPreviewShadow.preparations.single().ready(2000)
            } else publish(retained(a, 250))
            val host = range.view.parent as FrameLayout
            host.addView(root)
            root.addView(player, FrameLayout.LayoutParams(left + clipEnd, height))
            RangeViewSlots.mount(player, range.id, left, 0, width, height)
            layout()
            assertTrue(range.view.isAttachedToWindow && range.view.isShown)
            assertEquals(width, range.view.width)
        }

        fun layout() {
            val w = left + width + 160
            fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
            root.measure(exact(w), exact(height))
            root.layout(0, 0, w, height)
        }

        fun send(action: Int, x: Float) = input.one(action, left + x, 160f)

        fun dragFrom(x: Float, expectedStart: Boolean) {
            range.interval(0, 2000)
            assertTrue("DOWN at waveform x=$x", send(MotionEvent.ACTION_DOWN, x))
            assertTrue(send(MotionEvent.ACTION_MOVE, width / 2f))
            assertEquals(if (expectedStart) 1000 else 0, range.start)
            assertEquals(if (expectedStart) 2000 else 1000, range.end)
            assertTrue(send(MotionEvent.ACTION_UP, width / 2f))
        }
    }

    @Test fun bothBoundaryCentersAndVisibleOuterHalvesReachTheWaveformOwner() {
        val scene = Scene()
        val density = activity.resources.displayMetrics.density
        assertEquals(421f / 160f, density, .001f)
        for (x in listOf(-6f * density, 0f, width.toFloat(), width + 6f * density)) {
            scene.dragFrom(x, expectedStart = x <= 0)
        }
        assertFalse(scene.send(MotionEvent.ACTION_DOWN, width + 24f * density + 1f))
    }

    @Test fun endCenterDownRetainsOneOwnerWhileDraggingInwardAndReleasing() {
        val scene = Scene()
        var clicks = 0
        scene.range.view.setOnClickListener { clicks++ }
        scene.dragFrom(width.toFloat(), expectedStart = false)
        scene.send(MotionEvent.ACTION_CANCEL, 0f)
        assertEquals(1, clicks)
        assertEquals(1000, scene.range.end)
        assertEquals(1000, scene.range.cursor)
    }

    @Test fun ordinaryWaveformKeepsItsOriginalBounds() {
        val scene = Scene(trim = false)
        assertTrue(scene.send(MotionEvent.ACTION_DOWN, width - 1f))
        assertTrue(scene.send(MotionEvent.ACTION_UP, width / 2f))
        assertEquals(1000, live.positionMillis)
        assertFalse(scene.send(MotionEvent.ACTION_DOWN, width.toFloat()))
        assertFalse(scene.send(MotionEvent.ACTION_DOWN, -1f))
    }

    @Test fun directSiblingStillWinsOverExpandedTimelineNearHit() {
        val scene = Scene()
        val hits = mutableListOf<Int>()
        val sibling = View(activity).apply { setOnTouchListener { _, e -> hits += e.actionMasked; true } }
        scene.player.addView(sibling, 0, FrameLayout.LayoutParams(40, height).apply {
            leftMargin = scene.range.view.right
        })
        scene.layout()
        assertEquals(scene.range.view.right, sibling.left)
        assertTrue(left + width + 4 in sibling.left until sibling.right)
        assertTrue(160 in sibling.top until sibling.bottom)
        assertTrue(scene.send(MotionEvent.ACTION_DOWN, width + 4f))
        assertTrue(scene.send(MotionEvent.ACTION_UP, width + 4f))
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), hits)
        assertEquals(2000, scene.range.end)
    }

    @Test fun scrolledScaledHaloUsesTheCurrentCardInsetAtEachDown() {
        val scene = Scene()
        val view = scene.range.view
        scene.range.interval(0, 2000)
        view.pivotX = 0f
        view.scaleX = 0.5f
        scene.player.scrollTo(20, 0)
        assertSame(scene.player, view.parent)
        assertEquals(left, view.left)
        assertEquals(20, scene.player.scrollX)
        var clicks = 0
        view.setOnClickListener { clicks++ }
        fun sendAt(action: Int, localX: Float) =
            scene.send(action, localX * view.scaleX - scene.player.scrollX)

        // Both DOWNs hit the very same point beyond the transformed child.
        val edge = width + 8f
        view.trimCardInsetPx = 8
        assertFalse(sendAt(MotionEvent.ACTION_DOWN, edge))
        assertEquals(2000, scene.range.end)
        assertEquals(0, clicks)
        view.trimCardInsetPx = 9
        assertTrue(sendAt(MotionEvent.ACTION_DOWN, edge))
        assertTrue(sendAt(MotionEvent.ACTION_MOVE, width / 2f))
        assertEquals(0, scene.range.start)
        assertEquals(1000, scene.range.end)
        assertTrue(sendAt(MotionEvent.ACTION_UP, width / 2f))
        assertEquals(1, clicks)
    }

    @Test fun ancestorClipStillRejectsExpandedTargetOutsideThePlayer() {
        val scene = Scene(clipEnd = width + 20)
        scene.dragFrom(width + 10f, expectedStart = false)
        assertFalse(scene.send(MotionEvent.ACTION_DOWN, width + 21f))
        assertEquals(1000, scene.range.end)

        // The production catalog uses a full-width input plane over the painted card.
        // Widen that plane; a touch outside the supplied card edge must still miss.
        scene.player.layoutParams = FrameLayout.LayoutParams(left + width + 80, height)
        scene.layout()
        val inset = (14f * activity.resources.displayMetrics.density).toInt()
        scene.range.view.trimCardInsetPx = inset
        scene.dragFrom(width + inset - 1f, expectedStart = false)
        assertFalse(scene.send(MotionEvent.ACTION_DOWN, width + inset + 1f))
    }
}
