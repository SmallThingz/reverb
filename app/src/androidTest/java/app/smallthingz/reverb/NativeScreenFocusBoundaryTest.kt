package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ClearanceDial
import android.graphics.Rect
import android.os.Bundle
import android.view.FocusFinder
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeScreenFocusBoundaryTest {
    @Test fun settingsWheelMovesFocusWithinOptionsAndRefusesCoveredSettingsControls() = withNativeDropdownDevice {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val originalTouchMode = activity.window.decorView.isInTouchMode
        val id = "choice.sample"
        try {
            instrumentation.setInTouchMode(false)
            reveal(id)
            lateinit var opener: View
            lateinit var back: View
            runOnDeviceMain {
                opener = anchor(id)
                back = requireNotNull(surface.findViewWithTag<View>("nav:back"))
                assertTrue(back.requestFocus())
                assertSame(back, activity.window.currentFocus)
                assertTrue(opener.requestFocus())
                assertSame(opener, activity.window.currentFocus)
            }
            reveal(id)
            runOnDeviceMain { assertTrue(opener.performClick()) }
            fun options(panel: ViewGroup): List<View> {
                val labels = requireNotNull(item(id).dropdown).labels
                return (0 until panel.childCount).map(panel::getChildAt).filter {
                    it.isLaidOut && it.isShown && it.isFocusable && it.isEnabled &&
                        it.contentDescription?.toString() in labels
                }
            }
            await("Selected option and sibling accept keyboard focus") {
                val panel = popup()?.getChildAt(1) as? ViewGroup ?: return@await false
                val rows = options(panel)
                rows.any { it.isSelected } && rows.any { !it.isSelected }
            }
            lateinit var outgoing: View
            runOnDeviceMain {
                val panel = requireNotNull(popup()).getChildAt(1) as ViewGroup
                val rows = options(panel)
                val selected = rows.single { it.isSelected }
                outgoing = rows.first { !it.isSelected }
                assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, surface.descendantFocusability)
                assertTrue(selected.requestFocus())
                assertSame(selected, activity.window.currentFocus)
                assertTrue(selected.requestFocus())
                assertSame(selected, activity.window.currentFocus)
                assertTrue(outgoing.requestFocus())
                assertSame(outgoing, activity.window.currentFocus)
                for (covered in listOf(opener, back)) {
                    assertTrue(covered.isEnabled && covered.isAttachedToWindow)
                    assertFalse(covered.requestFocus())
                    assertSame(outgoing, activity.window.currentFocus)
                }
                assertTrue(actions.isEmpty())
                assertTrue(panel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, null))
            }
            await("Dismissal removes the focused option and restores the opener") {
                popup() == null && !outgoing.isAttachedToWindow && activity.window.currentFocus === opener
            }
            runOnDeviceMain {
                assertFalse(outgoing.isFocused)
                assertTrue(back.requestFocus())
                assertSame(back, activity.window.currentFocus)
                assertTrue(actions.isEmpty())
            }
        } finally {
            instrumentation.setInTouchMode(originalTouchMode)
        }
    }

    @Test fun removingFocusedAudioDialRejectsStaleFocusAndAllowsFreshDownSearch() {
        val saved = Bundle().apply {
            putBundle("native_onboarding_draft", Bundle().apply { putBoolean("silence", true) })
        }
        withOnboardingPager(2, 360, 540, false, saved = saved) {
            lateinit var retired: ClearanceDial
            val title = activity.getString(R.string.silence_title)
            await("Audio fit dial is laid out and enabled") {
                host.findViewWithTag<ClearanceDial>("clearance.fit")?.let {
                    it.isFocusable && it.isLaidOut && it.width > 0 && it.height > 0
                } == true
            }
            runOnDeviceMain {
                retired = requireNotNull(host.findViewWithTag<ClearanceDial>("clearance.fit"))
                assertTrue(retired.requestFocusFromTouch())
                assertSame(retired, activity.window.currentFocus)
                val toggle = views().filterIsInstance<TextView>().single {
                    it.isClickable && it.text.toString().substringBefore('\n') == title
                }
                assertTrue(toggle.performClick())
            }
            await("Silence off removes the previously focused dial from the Audio page") {
                !model.pages[2].items.single { it.id == "silence" }.checked &&
                    host.findViewWithTag<View>("clearance.fit") == null && !retired.isAttachedToWindow
            }
            runOnDeviceMain {
                val afterRemoval = activity.window.currentFocus
                assertNotSame(retired, afterRemoval)
                assertFalse(retired.isFocused)
                assertFalse(retired.requestFocus(View.FOCUS_DOWN, Rect(0, 70, 50, 100)))
                assertSame(afterRemoval, activity.window.currentFocus)
            }
            await("Settled Audio layout accepts a fresh directional search") {
                model.visible && !model.moving && pager.settledPage == 2 &&
                    pageScroll().isLaidOut && !pageScroll().isLayoutRequested && !pager.isLayoutRequested
            }
            runOnDeviceMain {
                val audio = pager.getChildAt(2)
                val target = requireNotNull(FocusFinder.getInstance().findNextFocus(pager, null, View.FOCUS_DOWN))
                assertTrue("Fresh search returned $target outside Audio", target === audio ||
                    generateSequence(target.parent) { it.parent }.any { it === audio })
                assertTrue(target.requestFocus(View.FOCUS_DOWN))
                val leaf = requireNotNull(activity.window.currentFocus)
                assertSame(leaf, audio.findFocus())
                assertTrue(leaf === target || generateSequence(leaf.parent) { it.parent }.any { it === target })
                assertEquals(2, pager.settledPage)
                assertEquals(listOf("silence"), actions)
            }
        }
    }
}
