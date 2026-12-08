package app.smallthingz.reverb.nativeui

import android.graphics.Rect
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.nativecomponents.reverb.NativeOnboardingBackPhase
import app.smallthingz.reverb.R
import app.smallthingz.reverb.runOnDeviceMain
import app.smallthingz.reverb.withOnboardingPager
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeOnboardingPreviewTextWindowTest {
    @Test fun previousPageLabelTracksBothEdgesAndLosesPreviewExposureOnCancel() =
        withOnboardingPager(1, 320, 300, false) {
            fun previous() = requireNotNull(pager.findViewWithTag<ScrollView>("onboarding.page.0"))
            fun label() = previous().descendants.filterIsInstance<TextView>().singleOrNull {
                it.text.toString() == activity.getString(R.string.onboarding_permissions_body)
            }
            await("layout of the retained prior-page text") { label()?.layout != null }
            runOnDeviceMain {
                val renderer = requireNotNull(window.mountedOnboardingPager())
                val text = requireNotNull(label())
                val previous = previous()
                val layout = requireNotNull(text.layout)
                val localTop = text.baseline - layout.getLineBaseline(0)
                val box = Rect(text.compoundPaddingLeft, localTop, text.compoundPaddingLeft + layout.width,
                    minOf(text.height, localTop + layout.height))
                previous.offsetDescendantRectToMyCoords(text, box)
                val pagerOrigin = IntArray(2).also(pager::getLocationOnScreen)
                for (edge in listOf(BackEventCompat.EDGE_LEFT, BackEventCompat.EDGE_RIGHT)) {
                    val phase = NativeOnboardingBackPhase(1, 0, edge)
                    try {
                        assertTrue(renderer.showBackPhase(phase, 0f))
                        assertFalse(text.createAccessibilityNodeInfo().isVisibleToUser)
                        for (p in listOf(.4f, .8f)) {
                            assertTrue(renderer.showBackPhase(phase, p))
                            assertSame(text, label())
                            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, previous.importantForAccessibility)
                            // Independent projection of the measured paragraph in the common pager frame.
                            val direction = if (edge == BackEventCompat.EDGE_LEFT) 1 else -1
                            val scale = .97f + .03f * p
                            val shift = -direction * pager.width * .08f * (1f - p)
                            fun project(value: Int, extent: Int, translation: Float): Int {
                                val center = extent / 2.0
                                return (center + translation + (value - center) * scale).roundToInt()
                            }
                            val expected = Rect(project(box.left, pager.width, shift),
                                project(box.top - previous.scrollY, pager.height, 0f),
                                project(box.right, pager.width, shift),
                                project(box.bottom - previous.scrollY, pager.height, 0f))
                            val exposedWidth = (p * pager.width).roundToInt()
                            val strip = if (direction > 0) Rect(0, 0, exposedWidth, pager.height)
                                else Rect(pager.width - exposedWidth, 0, pager.width, pager.height)
                            assertTrue(expected.intersect(strip))
                            val visiblePager = Rect()
                            assertTrue(pager.getLocalVisibleRect(visiblePager))
                            assertTrue(expected.intersect(visiblePager))
                            expected.offset(pagerOrigin[0], pagerOrigin[1])
                            val node = text.createAccessibilityNodeInfo()
                            assertTrue(node.isVisibleToUser)
                            assertEquals(text.text.toString(), node.text.toString())
                            assertEquals(expected, Rect().also(node::getBoundsInScreen))
                        }

                        assertTrue(renderer.showBackPhase(phase, 1f))
                        previous.scrollTo(0, box.centerY())
                        assertTrue("Mounted text must straddle the top of its scroll viewport",
                            previous.scrollY in (box.top + 1) until box.bottom)
                        val clipped = Rect(box).apply { offset(0, -previous.scrollY) }
                        val visiblePager = Rect()
                        assertTrue(pager.getLocalVisibleRect(visiblePager))
                        assertTrue(clipped.intersect(visiblePager))
                        clipped.offset(pagerOrigin[0], pagerOrigin[1])
                        val node = text.createAccessibilityNodeInfo()
                        assertTrue(node.isVisibleToUser)
                        assertEquals(clipped, Rect().also(node::getBoundsInScreen))
                    } finally {
                        previous.scrollTo(0, 0)
                        renderer.endBackPhase(phase, 1)
                    }
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                        previous.importantForAccessibility)
                    assertFalse(text.createAccessibilityNodeInfo().isVisibleToUser)
                }
            }
        }

    @Test fun shownForegroundInAnotherParentInvalidatesOnlyThePreviewExposure() =
        withOnboardingPager(1, 320, 300, false) {
            fun frame() = android.widget.FrameLayout(activity)
            lateinit var viewport: android.widget.FrameLayout
            lateinit var other: android.widget.FrameLayout
            lateinit var label: TextView
            lateinit var front: View
            lateinit var overlay: android.widget.FrameLayout
            runOnDeviceMain {
                overlay = frame().apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
                viewport = frame()
                other = frame()
                val previous = frame()
                label = TextView(activity).apply { text = "Previous"; setPadding(0, 0, 0, 0) }
                front = View(activity).apply { setBackgroundColor(android.graphics.Color.BLACK) }
                previous.addView(label, 120, 64)
                viewport.addView(previous, 120, 64)
                viewport.addView(front, 40, 64)
                overlay.addView(viewport, 120, 64)
                overlay.addView(other, 120, 64)
                val layers = app.smallthingz.nativecomponents.reverb.NativeOnboardingPreviewLayers(previous, viewport, front)
                app.smallthingz.nativecomponents.reverb.NativeOnboardingPreviewText { layers }.bind(previous)
                activity.findViewById<android.widget.FrameLayout>(android.R.id.content).addView(overlay, 120, 64)
            }
            try {
                fun checkExposure(sameParent: Boolean) {
                    await("both real branches laid out after foreground transfer") {
                        label.layout != null && !overlay.isLayoutRequested && !front.isLayoutRequested &&
                            front.width == 40 && front.height == 64 && front.isShown && label.isShown
                    }
                    runOnDeviceMain {
                        assertSame(if (sameParent) viewport else other, front.parent)
                        val frontBox = Rect()
                        assertTrue(front.getGlobalVisibleRect(frontBox))
                        val layout = requireNotNull(label.layout)
                        val top = label.baseline - layout.getLineBaseline(0)
                        val origin = IntArray(2).also(label::getLocationOnScreen)
                        val partial = Rect(40, maxOf(0, top), layout.width, minOf(label.height, top + layout.height))
                        assertTrue(partial.width() > 0 && partial.height() > 0)
                        partial.offset(origin[0], origin[1])
                        val node = label.createAccessibilityNodeInfo()
                        assertEquals(sameParent, node.isVisibleToUser)
                        assertEquals(if (sameParent) partial else Rect(), Rect().also(node::getBoundsInScreen))
                    }
                }
                checkExposure(true)
                runOnDeviceMain { viewport.removeView(front); other.addView(front, 40, 64) }
                checkExposure(false)
                runOnDeviceMain { other.removeView(front); viewport.addView(front, 40, 64) }
                checkExposure(true)
            } finally {
                runOnDeviceMain { (overlay.parent as android.view.ViewGroup).removeView(overlay) }
            }
        }
}
