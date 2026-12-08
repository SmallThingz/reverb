package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerHost

import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.widget.Button
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeOnboardingTouchBoundsTest {
    // Integer projections of the original 421dpi vectors (48dp = 126.3px).
    @Test fun scrolledLargeRowKeepsItsSourceTouchTopAcrossViewportClip() =
        checkTarget(Rect(0, -43, 954, 702), Rect(0, -43, 954, 702))

    @Test fun fartherPartialRowIsLimitedToHalfMinimumBeyondAncestor() =
        checkTarget(Rect(0, -200, 954, 545), Rect(0, -63, 954, 545))

    @Test fun whollyOffscreenRowDoesNotAcquireExpandedClipAdmission() =
        checkTarget(Rect(0, -300, 954, -1), Rect())

    @Test fun smallInitialTargetExpandsSymmetricallyBeforeAncestorClipping() =
        checkTarget(Rect(0, 0, 104, 104), Rect(-11, -11, 115, 115), small = true)

    @Suppress("DEPRECATION")
    private fun checkTarget(row: Rect, expected: Rect, small: Boolean = false) =
        withOnboardingPager(1, 480, 880, false) {
            runOnDeviceMain {
                val viewport = pageScroll()
                val action = views().filterIsInstance<Button>().single {
                    it.text.toString().lineSequence().first() == activity.getString(R.string.onboarding_looping_title)
                }
                val resources = action.resources
                val config = Configuration(resources.configuration)
                val metrics = DisplayMetrics().apply { setTo(resources.displayMetrics) }
                try {
                    resources.updateConfiguration(Configuration(config).apply { densityDpi = 421 }, null)
                    assertEquals(421 / 160f, resources.displayMetrics.density, .00001f)
                    // Give the actual clipping layers room on every side. The captured
                    // origin (63,153) is relative to the mounted pager host, not the display.
                    val surface = pager.parent as NativeOnboardingPagerHost<*, *>
                    surface.layout(surface.left, surface.top, surface.left + 1150, surface.top + 2350)
                    pager.layout(0, 0, 1150, 2150)
                    viewport.layout(63, 153, 63 + if (small) 104 else 954, 153 + if (small) 104 else 1954)
                    viewport.scrollTo(0, 0)
                    val origin = IntArray(2).also(viewport::getLocationOnScreen)
                    val pos = IntArray(2).also(action::getLocationOnScreen)
                    val x = action.left + origin[0] - pos[0] + row.left
                    val y = action.top + origin[1] - pos[1] + row.top
                    action.layout(x, y, x + row.width(), y + row.height())
                    val actual = Rect()
                    val node = action.createAccessibilityNodeInfo()
                    try {
                        node.getBoundsInScreen(actual)
                        assertEquals(!expected.isEmpty, node.isVisibleToUser)
                    } finally { node.recycle() }
                    if (!actual.isEmpty) actual.offset(-origin[0], -origin[1])
                    assertEquals(expected, actual)

                    // Deliver through the real pager hierarchy. An exposed portion
                    // accepts a tap. A completely clipped row cannot claim its old slot.
                    val hostOrigin = IntArray(2).also(host::getLocationOnScreen)
                    val tapX = (origin[0] - hostOrigin[0] + 32).toFloat()
                    fun tap(localY: Int) {
                        val tapY = (origin[1] - hostOrigin[1] + localY).toFloat()
                        val now = SystemClock.uptimeMillis()
                        for (kind in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                            val event = MotionEvent.obtain(now, now, kind, tapX, tapY, 0)
                            try { host.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                    }
                    // The released vertical scroll layer rejects y < 0 even where
                    // the accessible target can retain a halo above that layer.
                    tap(-8)
                    if (!expected.isEmpty) tap(32)
                } finally { resources.updateConfiguration(config, metrics) }
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            runOnDeviceMain {
                assertEquals(if (expected.isEmpty) 0 else 1, actions.count { it == "buffer.loop" })
            }
        }
}
