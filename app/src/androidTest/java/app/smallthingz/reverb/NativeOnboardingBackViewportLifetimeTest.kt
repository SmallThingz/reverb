package app.smallthingz.reverb

import androidx.activity.BackEventCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeOnboardingBackViewportLifetimeTest {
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
