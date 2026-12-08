package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeOnboardingBack
import app.smallthingz.nativecomponents.reverb.NativeOnboardingBackPhase
import android.graphics.Rect
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeOnboardingBackViewportLifetimeTest {
    @Test fun firstPlacementPaintsBothRealBodiesBeforePredictiveBackAndRestoresAtUnchangedSize() =
        withOnboardingPager(1, 320, 420, false) {
            runOnDeviceMain {
                fun placeHost() {
                    fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
                    host.measure(exact(host.width), exact(host.height))
                    host.layout(host.left, host.top, host.right, host.bottom)
                }

                val old = requireNotNull(window.mountedOnboardingPager())
                window.setStarted(false)
                window.setStarted(true)
                window.present("onboarding", screen.page())
                placeHost()
                val mounted = requireNotNull(window.mountedOnboardingPager())
                assertNotSame(old, mounted)
                val prior = mounted.pager.getChildAt(0) as ScrollView
                val source = mounted.pager.getChildAt(1) as ScrollView
                fun label(body: ScrollView, res: Int): TextView = body.descendants.filterIsInstance<TextView>().single {
                    it.text.toString().lineSequence().first() == activity.getString(res)
                }
                val permission = label(prior, R.string.onboarding_microphone_title)
                val buffer = label(source, R.string.onboarding_one_shot_title)
                for (child in listOf(permission, buffer)) {
                    assertTrue(child.isAttachedToWindow && child.isLaidOut && child.width > 0 && child.height > 0)
                    assertTrue(requireNotNull(child.layout).lineCount > 0)
                }

                val back = NativeOnboardingBack(screen, window::mountedOnboardingPager)
                try {
                    assertTrue(back.start(BackEventCompat(0f, 0f, .4f, BackEventCompat.EDGE_LEFT)))
                    assertEquals(source.width * .4f, source.translationX, .001f)
                    assertEquals(-prior.width * .08f * .6f, prior.translationX, .001f)
                    assertEquals(.982f, prior.scaleX, .00001f)
                    val intro = prior.descendants.filterIsInstance<TextView>().single {
                        it.text.toString() == activity.getString(R.string.onboarding_permissions_body)
                    }
                    val node = intro.createAccessibilityNodeInfo()
                    try {
                        val bounds = Rect().also(node::getBoundsInScreen)
                        val origin = IntArray(2).also(mounted.pager::getLocationOnScreen)
                        assertTrue(node.isVisibleToUser && !bounds.isEmpty)
                        assertTrue(bounds.left >= origin[0] && bounds.right <= origin[0] + source.translationX + 1f)
                    } finally {
                        node.recycle()
                    }
                    assertSame(permission, label(prior, R.string.onboarding_microphone_title))
                    assertSame(buffer, label(source, R.string.onboarding_one_shot_title))
                } finally {
                    back.clear()
                }

                val size = prior.width to prior.height
                val target = prior.scrollY + 24
                assertTrue(prior.getChildAt(0).height - prior.height >= target)
                val reported = mutableListOf<Int>()
                prior.requestLayout()
                val current = requireNotNull(screen.page().onboardingPager)
                mounted.bind(current.copy(vertical = current.vertical.toMutableList().apply { this[0] = target },
                    onVertical = { page, y -> if (page == 0) reported += y }))
                placeHost()
                assertEquals(size, prior.width to prior.height)
                assertEquals(target, prior.scrollY)
                assertEquals(target, reported.last())
            }
        }

    @Test fun detachedAndReboundMountRejectsAllRetiredIdentities() = withOnboardingPager(1, 320, 420, false) {
        runOnDeviceMain {
            val mounted = requireNotNull(window.mountedOnboardingPager())
            fun token() = NativeOnboardingBackPhase(1, 0, BackEventCompat.EDGE_LEFT)
            val detached = token()
            assertTrue(mounted.showBackPhase(detached, .4f))
            val index = host.indexOfChild(mounted)
            val params = mounted.layoutParams
            host.removeView(mounted)
            host.addView(mounted, index, params)
            assertFalse(mounted.showBackPhase(detached, 1f))

            val rebound = token()
            assertTrue(mounted.showBackPhase(rebound, .4f))
            val pages = model.pages.toMutableList()
            pages[0] = pages[0].copy(title = pages[0].title + "!")
            mounted.bind(model.copy(pages = pages))
            assertFalse(mounted.showBackPhase(rebound, 1f))

            val fresh = token()
            assertTrue(mounted.showBackPhase(fresh, .4f))
            mounted.endBackPhase(detached, 0)
            assertTrue(mounted.showBackPhase(fresh, .8f))
            mounted.endBackPhase(fresh, 1)
            for (retired in listOf(detached, rebound, fresh)) {
                assertFalse(mounted.showBackPhase(retired, 1f))
                mounted.endBackPhase(retired, 0)
            }
            assertEquals(1, pager.settledPage)
        }
    }
}
