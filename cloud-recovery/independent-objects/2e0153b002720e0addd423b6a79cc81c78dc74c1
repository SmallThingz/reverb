package app.smallthingz.reverb

import android.graphics.Rect
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativePagerBringIntoViewTest {
    private fun OnboardingPagerDeviceFixture.control(stringId: Int): TextView {
        val title = activity.getString(stringId)
        return views().filterIsInstance<TextView>().single {
            it.isClickable && it.isEnabled && it.text.toString().lineSequence().firstOrNull() == title
        }
    }

    private fun OnboardingPagerDeviceFixture.frame(block: () -> Unit) {
        val done = CountDownLatch(1)
        var result: Result<Unit>? = null
        runOnDeviceMain {
            pager.postOnAnimation {
                result = runCatching(block)
                done.countDown()
            }
        }
        assertTrue("Pager frame was not delivered", done.await(5, TimeUnit.SECONDS))
        requireNotNull(result).getOrThrow()
    }

    private fun OnboardingPagerDeviceFixture.settled(at: Int) =
        step == at && pager.settledPage == at && pager.currentPage == at &&
            pager.currentPageOffsetFraction == 0f && pager.admitsActions

    @Test fun revokedFocusCannotConsumePendingFrameInEitherDirection() {
        for (rtl in listOf(false, true)) withOnboardingPager(0, 320, 420, rtl) {
            lateinit var footer: TextView
            runOnDeviceMain {
                val next = control(R.string.onboarding_one_shot_title)
                footer = control(R.string.onboarding_continue)
                assertTrue(next.requestFocusFromTouch())
                assertSame(next, pager.findFocus())
                assertTrue(footer.requestFocusFromTouch())
                assertNull(pager.findFocus())
            }
            // Cross both the queued reveal and its first possible animator update.
            repeat(3) { frame {
                assertTrue(footer.isFocused)
                assertTrue(settled(0))
                assertEquals(0f, pager.getChildAt(0).translationX, 0f)
            } }
        }
    }

    @Test fun reachableReplacementSurvivesStaleBoundaryDeltaInEitherDirection() {
        for (rtl in listOf(false, true)) withOnboardingPager(0, 320, 420, rtl) {
            lateinit var target: TextView
            runOnDeviceMain {
                // Absolute page coordinates 3.4..3.7 are past the final page. Replace that
                // request before its posted frame with 2.4..2.7 on the real last page.
                val last = pager.getChildAt(2)
                val width = pager.width
                fun request(start: Float, end: Float): Boolean {
                    val left = if (rtl) 1f - end else start
                    val right = if (rtl) 1f - start else end
                    return last.requestRectangleOnScreen(Rect((left * width).toInt(), 0,
                        (right * width).toInt(), last.height), false)
                }
                assertTrue(request(1.4f, 1.7f))
                assertTrue(request(.4f, .7f))
                target = control(R.string.silence_title)
                assertTrue(control(R.string.onboarding_continue).requestFocusFromTouch())
            }
            await("reachable replacement settled at the final page") { settled(2) }
            runOnDeviceMain {
                assertEquals(0f, pager.getChildAt(2).translationX, 0f)
                assertTrue(target.getGlobalVisibleRect(Rect()))
                assertTrue(actions.isEmpty())

                // Here the stale rectangle clamps to page zero, while the new request
                // must settle at page one. Dropping the replacement changes the outcome.
                val first = pager.getChildAt(0)
                val outside = if (rtl) first.width * 2 else -first.width
                assertTrue(first.requestRectangleOnScreen(Rect(outside, 0, outside + 10, 20), false))
                val buffer = control(R.string.onboarding_one_shot_title)
                assertTrue(buffer.requestRectangleOnScreen(Rect(0, 0, buffer.width, buffer.height), false))
            }
            await("replacement won over the opposite boundary") { settled(1) }
        }
    }

    @Test fun finalTailRetargetCompletesVisibleInEitherDirection() {
        for (rtl in listOf(false, true)) withOnboardingPager(0, 320, 420, rtl) {
            runOnDeviceMain { assertTrue(control(R.string.onboarding_one_shot_title).requestFocusFromTouch()) }
            await("first reveal reached exactly one page") { settled(1) }
            val reversed = CountDownLatch(1)
            var result: Result<Unit>? = null
            runOnDeviceMain {
                assertEquals(0f, pager.getChildAt(1).translationX, 0f)
                assertTrue(control(R.string.silence_title).requestFocusFromTouch())
                // Queue after the reveal's own posted frame in the same UI turn. The
                // second request is admitted, and its next or terminal frame may be pending.
                pager.postOnAnimation {
                    result = runCatching {
                        assertTrue("Second reveal started", !pager.admitsActions || settled(2))
                        pager.findFocus()?.clearFocus()
                        val first = pager.getChildAt(0)
                        val left = if (rtl) .6f else .1f
                        assertTrue(first.requestRectangleOnScreen(Rect((first.width * left).toInt(), 0,
                            (first.width * (left + .3f)).toInt(), first.height), false))
                    }
                    reversed.countDown()
                }
            }
            assertTrue(reversed.await(5, TimeUnit.SECONDS))
            requireNotNull(result).getOrThrow()
            await("latest rectangle visible on the first page") { settled(0) }
            frame {
                val first = pager.getChildAt(0)
                assertEquals(0f, first.translationX, 0f)
                assertTrue(first.getGlobalVisibleRect(Rect()))
                assertTrue(actions.isEmpty())
            }
        }
    }
}
