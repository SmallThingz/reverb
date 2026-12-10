package app.smallthingz.reverb

import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeMainMinimumTouchClipTest {
    /** Both input rectangles and the observed semantic bounds use the same pixel origin. */
    private fun assertMountedClip(target: Rect, clip: Rect, expected: Rect?) {
        SourceFocusWindowFixture().exercise {
            runOnDeviceMain {
                val control = button
                val layer = control.parent as ViewGroup
                val container = layer.parent as ViewGroup
                // Leave room around the vector so the display edge cannot supply the clip.
                val x = container.scrollX + 96
                val y = container.scrollY + 32
                layer.layout(x + clip.left, y + clip.top, x + clip.right, y + clip.bottom)
                control.layout(target.left - clip.left, target.top - clip.top,
                    target.right - clip.left, target.bottom - clip.top)
                val origin = IntArray(2)
                layer.getLocationOnScreen(origin)
                val node = control.createAccessibilityNodeInfo()
                try {
                    val actual = Rect()
                    node.getBoundsInScreen(actual)
                    if (expected == null) {
                        assertTrue("Wholly clipped target has semantic bounds $actual", actual.isEmpty)
                        assertTrue("Wholly clipped action is visible to accessibility", !node.isVisibleToUser)
                    } else {
                        assertTrue("Mounted action must be visible", node.isVisibleToUser)
                        actual.offset(clip.left - origin[0], clip.top - origin[1])
                        assertEquals(expected, actual)
                    }
                } finally {
                    node.recycle()
                }
                // Route an actual tap through the ancestor that owns the clipped layer.
                // In the partial vector the topmost admitted pixel is outside the visual clip.
                val pointX = expected?.centerX() ?: target.centerX()
                val pointY = expected?.top ?: target.centerY()
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now, action, x + pointX + 0.5f, y + pointY + 0.5f, 0)
                    try { container.dispatchTouchEvent(event) } finally { event.recycle() }
                }
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            runOnDeviceMain {
                assertEquals(if (expected == null) emptyList<String>() else listOf("continue"), actions)
            }
        }
    }

    @Test fun fortySixPixelControlKeepsItsFortyEightPixelSemanticTarget() {
        assertMountedClip(Rect(-1, -1, 47, 47), Rect(0, 0, 46, 46), Rect(-1, -1, 47, 47))
    }

    @Test fun partiallyClippedControlRetainsSourceHalfTargetOutsideScrollEdge() {
        assertMountedClip(Rect(0, -25, 100, 25), Rect(0, 0, 100, 100), Rect(0, -24, 100, 25))
    }

    @Test fun whollyOutsideControlCannotGainAnIntersectionFromTargetExpansion() {
        assertMountedClip(Rect(-80, 5, -32, 53), Rect(0, 0, 100, 100), null)
    }

    @Test fun clipCoordinatesRemainRelativeToActualLayerOrigin() {
        assertMountedClip(Rect(9, 19, 57, 67), Rect(10, 20, 56, 66), Rect(9, 19, 57, 67))
    }
}
