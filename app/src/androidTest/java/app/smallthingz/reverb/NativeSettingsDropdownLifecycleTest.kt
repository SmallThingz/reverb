package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownWindow
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.os.Build
import android.os.Handler
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSettingsDropdownLifecycleTest {
    @Test fun parentWindowBlurKeepsRealAudioPopupMountedUntilDispatchReturns() = withNativeDropdownDevice {
        val id = "choice.sample"
        reveal(id)
        lateinit var opening: FrameLayout
        lateinit var panel: ViewGroup
        lateinit var oldOption: View
        lateinit var selectionAtBlur: NativeSettingsDropdownModel
        lateinit var draftAtBlur: SettingsSnapshot
        var revisionAtBlur = -1L
        var callsAtBlur = 0
        lateinit var handler: Handler
        lateinit var removal: Runnable

        runOnDeviceMain {
            assertEquals(1, content.childCount)
            assertSame(surface, content.getChildAt(0))
            assertTrue(anchor(id).performClick())
            opening = requireNotNull(popup())
            assertSame(content, opening.parent)
            assertEquals(item(id).label, opening.accessibilityPaneTitle)
            assertTrue(opening.hasWindowFocus())
            panel = opening.getChildAt(1) as ViewGroup
            // Posting and cancelling must use the identical Handler/Runnable pair.
            val controller = panel.javaClass.getDeclaredField("this\$0").run {
                isAccessible = true
                get(panel) as NativeSettingsDropdownWindow
            }
            fun member(name: String) = controller.javaClass.getDeclaredField(name).run {
                isAccessible = true
                get(controller)
            }
            handler = member("handler") as Handler
            removal = member("remove") as Runnable
            if (Build.VERSION.SDK_INT >= 29) assertFalse(handler.hasCallbacks(removal))
            oldOption = (0 until panel.childCount).map(panel::getChildAt).single { it.isSelected }
            val originalDraft = settingsOwner.snapshot
            val originalRevision = settingsOwner.state.editRevision
            val initial = requireNotNull(item(id).dropdown)
            val delta = if (initial.selected < initial.keys.lastIndex) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            assertTrue(panel.performAccessibilityAction(delta, null))
            selectionAtBlur = requireNotNull(item(id).dropdown)
            draftAtBlur = settingsOwner.snapshot
            revisionAtBlur = settingsOwner.state.editRevision
            callsAtBlur = actions.size
            if (ValueAnimator.areAnimatorsEnabled()) {
                assertEquals("A step still settling in this UI turn must be pending", initial, selectionAtBlur)
                assertEquals(originalDraft, draftAtBlur)
                assertEquals(originalRevision, revisionAtBlur)
                assertEquals(0, callsAtBlur)
            }

            content.dispatchWindowFocusChanged(false)
            assertEquals("Focus dispatch cannot remove a sibling during traversal", 2, content.childCount)
            assertSame(opening, content.getChildAt(1))
            assertTrue(opening.isAttachedToWindow)
            if (Build.VERSION.SDK_INT >= 29) assertTrue(handler.hasCallbacks(removal))
            assertFalse("Input is revoked synchronously on blur", panel.performAccessibilityAction(delta, null))
            opening.getChildAt(0).performClick()
            oldOption.performClick()
            assertEquals(callsAtBlur, actions.size)
        }
        await("posted popup removal after focus dispatch") { !opening.isAttachedToWindow }
        // Let a longer animator on Android's own scaled clock finish. A leaked 210ms
        // settle would have delivered its staged edit by this point.
        val elapsed = CountDownLatch(1)
        runOnDeviceMain {
            if (Build.VERSION.SDK_INT >= 29) assertFalse(handler.hasCallbacks(removal))
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 300
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = elapsed.countDown()
                })
                start()
            }
        }
        assertTrue("Android animation clock did not settle", elapsed.await(10, TimeUnit.SECONDS))
        runOnDeviceMain {
            assertEquals(1, content.childCount)
            assertSame(surface, content.getChildAt(0))
            assertNotEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, surface.importantForAccessibility)
            content.dispatchWindowFocusChanged(true)
            oldOption.performClick()
            assertFalse(panel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, null))
            assertEquals(selectionAtBlur, item(id).dropdown)
            assertEquals(draftAtBlur, settingsOwner.snapshot)
            assertEquals(revisionAtBlur, settingsOwner.state.editRevision)
            assertEquals(callsAtBlur, actions.size)
            assertTrue(anchor(id).performClick())
            assertNotSame(opening, requireNotNull(popup()))
        }
    }

    @Test fun retiredOptionCannotCommitOrDismissReplacementOnTheSameEnabledAnchor() = withNativeDropdownDevice {
        val id = "choice.rate"
        reveal(id)
        lateinit var face: ViewGroup
        lateinit var old: FrameLayout
        lateinit var fresh: FrameLayout
        lateinit var retiredOption: View
        fun alternative(overlay: FrameLayout): View? {
            val panel = overlay.getChildAt(1) as ViewGroup
            val labels = requireNotNull(item(id).dropdown).labels
            return (0 until panel.childCount).map(panel::getChildAt).firstOrNull {
                it.isFocusable && !it.isSelected && it.contentDescription?.toString() in labels
            }
        }
        runOnDeviceMain {
            face = anchor(id)
            assertTrue(face.performClick())
            old = requireNotNull(popup())
        }
        await("Original nonselected rate can accept input") { alternative(old) != null }
        runOnDeviceMain {
            retiredOption = requireNotNull(alternative(old))
            val original = requireNotNull(item(id).dropdown)
            val revision = settingsOwner.state.editRevision
            presentation = { page -> page.copy(items = page.items.map { row ->
                if (row.id != id) row else {
                    val m = requireNotNull(row.dropdown)
                    row.copy(dropdown = m.copy(keys = m.keys.reversed(), labels = m.labels.reversed(),
                        selected = m.keys.lastIndex - m.selected))
                }
            }) }
            invalidate()
            assertFalse(old.isAttachedToWindow)
            assertSame(face, anchor(id))
            assertTrue(face.isEnabled && face.performClick())
            fresh = requireNotNull(popup())
            assertNotSame(old, fresh)
            retiredOption.performClick()
            old.getChildAt(0).performClick()
            assertFalse(old.getChildAt(1).performAccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, null))
            assertSame(fresh, popup())
            assertTrue(fresh.isAttachedToWindow)
            assertEquals(original, item(id).dropdown)
            assertEquals(revision, settingsOwner.state.editRevision)
            assertTrue(actions.isEmpty())
        }
        await("Replacement nonselected rate can accept input") { alternative(fresh) != null }
        runOnDeviceMain {
            val option = requireNotNull(alternative(fresh))
            val model = requireNotNull(item(id).dropdown)
            val index = model.labels.indexOf(option.contentDescription.toString())
            assertTrue(index in model.keys.indices && index != model.selected)
            assertTrue(option.performClick())
            assertEquals(listOf(id to model.keys[index]), actions)
            assertEquals(model.keys[index], requireNotNull(item(id).dropdown).let { it.keys[it.selected] })
        }
    }
}
