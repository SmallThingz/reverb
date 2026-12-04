package app.smallthingz.reverb.nativeui

import android.graphics.Rect
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.reverb.NativeOnboardingBackPhase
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
}
