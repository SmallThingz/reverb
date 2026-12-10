package app.smallthingz.reverb

import android.view.accessibility.AccessibilityNodeInfo
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeOnboardingPageScrollTest {
    @Test fun idleFractionalRestoreKeepsVisibleBufferActionAdmitted() =
        withOnboardingPager(step = 1, widthDp = 320, heightDp = 420, rtl = false, offset = .25f) {
            await("idle fractional viewport") {
                val frame = lastPosition
                frame != null && frame.visible && !frame.moving && frame.page == 1 &&
                    kotlin.math.abs(frame.offset - .25f) <= 1f / pager.width &&
                    kotlin.math.abs(pager.currentPageOffsetFraction - frame.offset) <= 1f / pager.width
            }
            var expectedChecked = false
            runOnDeviceMain {
                assertEquals(1, pager.settledPage)
                val label = activity.getString(R.string.onboarding_one_shot_title)
                val row = views().filterIsInstance<TextView>().single {
                    it.text.toString().lineSequence().first() == label && it.isClickable
                }
                val node = row.createAccessibilityNodeInfo()
                val checked = try {
                    assertTrue(node.isVisibleToUser)
                    assertTrue(node.isEnabled)
                    node.isChecked
                } finally { node.recycle() }
                assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(listOf("buffer.one"), actions)
                expectedChecked = !checked
                assertEquals(1, step)
            }
            await("updated buffer draft on the same idle page") {
                step == 1 && model.pages[1].items.single { it.id == "buffer.one" }.checked == expectedChecked
            }
        }

    @Test fun compactPageRestoresItsVerticalPositionWithoutMovingTheNeighbor() =
        withOnboardingPager(step = 0, widthDp = 240, heightDp = 180, rtl = false) {
            fun footer(label: Int) = views().filterIsInstance<Button>().single {
                it.text.toString() == activity.getString(label)
            }
            fun scrollBody() {
                fun fixedFooterY() = IntArray(2).also {
                    requireNotNull(host.findViewWithTag<View>("onboarding.footer")).getLocationOnScreen(it)
                }[1]
                var footerY = 0
                var before = 0
                runOnDeviceMain {
                    footerY = fixedFooterY()
                    val scroller = pageScroll()
                    before = scroller.scrollY
                    assertTrue(scroller.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                }
                await("vertical scroll past $before") { pageScroll().scrollY > before }
                var previous = before
                var changedAt = SystemClock.uptimeMillis()
                await("end of vertical scroll animation") {
                    val current = pageScroll().scrollY
                    if (current != previous) {
                        previous = current
                        changedAt = SystemClock.uptimeMillis()
                    }
                    SystemClock.uptimeMillis() - changedAt >= 100
                }
                runOnDeviceMain {
                    assertEquals(footerY, fixedFooterY())
                    val saved = requireNotNull(screen.saveState().getBundle("native_onboarding_viewport"))
                    assertEquals(pageScroll().scrollY, requireNotNull(saved.getIntArray("vertical"))[step])
                }
            }
            scrollBody()
            var permissionsOffset = 0
            runOnDeviceMain {
                permissionsOffset = pageScroll().scrollY
                assertTrue(permissionsOffset > 0)
                assertTrue(footer(R.string.onboarding_continue).performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            await("fresh buffer page at the top") { step == 1 && pageScroll().scrollY == 0 }
            scrollBody()
            var buffersOffset = 0
            runOnDeviceMain {
                buffersOffset = pageScroll().scrollY
                assertTrue(buffersOffset > 0)
                assertTrue(footer(R.string.onboarding_back).performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            await("previous permissions page offset") { step == 0 && pageScroll().scrollY == permissionsOffset }
            runOnDeviceMain {
                assertTrue(footer(R.string.onboarding_continue).performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            await("previous buffer page offset") { step == 1 && pageScroll().scrollY == buffersOffset }
        }
}
