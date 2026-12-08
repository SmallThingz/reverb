package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeCompressionSlider
import app.smallthingz.nativecomponents.reverb.NativeOnboardingBack
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeOnboardingCompressionSliderTest {
    private val restoredAudio get() = Bundle().apply {
        putBundle("native_onboarding_draft", Bundle().apply {
            putInt("audio_editor_version", 1)
            putBoolean("original_compression", false)
            putBoolean("compression", true)
            putInt("original_level", 7)
            putInt("level", 2)
        })
    }

    private fun OnboardingPagerDeviceFixture.draftLevel() =
        requireNotNull(screen.saveState().getBundle("native_onboarding_draft")).getInt("level", -1)

    private fun OnboardingPagerDeviceFixture.reveal(): NativeCompressionSlider {
        fun slider() = views().filterIsInstance<NativeCompressionSlider>().singleOrNull()
        await("Audio page published its interactive compression slider") {
            val published = model.pages[2].items.singleOrNull { it.kind == "compression-slider" }
            slider()?.let { it.tag == published?.id && it.isLaidOut && it.input().isEnabled && it.input().height > 0 } == true
        }
        lateinit var root: NativeCompressionSlider
        runOnDeviceMain {
            root = requireNotNull(slider())
            val input = root.input()
            val rect = Rect(0, 0, input.width, input.height)
            pageScroll().offsetDescendantRectToMyCoords(input, rect)
            pageScroll().scrollTo(0, rect.centerY() - pageScroll().height / 2)
        }
        await("Visible, focused Audio page") { root.hasWindowFocus() && root.input().getGlobalVisibleRect(Rect()) }
        return root
    }

    private fun NativeCompressionSlider.input() = requireNotNull(findViewWithTag<View>("compression.slider.input"))

    private fun View.progress(value: Float) = performAccessibilityAction(android.R.id.accessibilityActionSetProgress,
        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) })

    private fun View.currentLevel(): Float {
        val node = createAccessibilityNodeInfo()
        return try { node.rangeInfo.current } finally { node.recycle() }
    }

    private fun touch(input: View, down: Long, action: Int): Boolean {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, input.width * .84f, input.height / 2f, 0)
        return try { input.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun restoredAudioSliderPublishesDiscreteDraftAndMirrorsKeysAndLabelsInRtl() =
        withOnboardingPager(2, 360, 540, true, saved = restoredAudio) {
            val root = reveal()
            lateinit var input: View
            lateinit var id: String
            val durable = getConfiguredFlacCompression(activity)
            runOnDeviceMain {
                input = root.input()
                id = root.tag as String
                assertEquals(id, model.pages[2].items.single { it.kind == "compression-slider" }.id)
                assertTrue(id.startsWith("level."))
                assertEquals(2, draftLevel())
                val faster = requireNotNull(root.findViewWithTag<TextView>("compression.slider.faster"))
                val smaller = requireNotNull(root.findViewWithTag<TextView>("compression.slider.smaller"))
                assertEquals(activity.getString(R.string.compression_faster), faster.text.toString())
                assertEquals(activity.getString(R.string.compression_smaller), smaller.text.toString())
                assertTrue("logical start is on the right", faster.left >= smaller.right)
                val density = input.resources.displayMetrics.density
                val verticalPad = (12 * density).roundToInt()
                val bodyHeight = (44 * density).roundToInt()
                val rowHeight = maxOf((48 * density).roundToInt(), bodyHeight)
                assertEquals(bodyHeight, input.height)
                assertEquals(verticalPad + ((rowHeight - bodyHeight) / 2f).roundToInt(), input.top)
                assertEquals(2 * verticalPad + rowHeight + maxOf(faster.measuredHeight, smaller.measuredHeight),
                    root.height)
                assertEquals(verticalPad + rowHeight, faster.top)
                assertEquals(verticalPad + rowHeight, smaller.top)
                val node = input.createAccessibilityNodeInfo()
                try {
                    assertEquals(SeekBar::class.java.name, node.className.toString())
                    assertEquals(activity.getString(R.string.compression_level), node.contentDescription.toString())
                    assertEquals(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, node.rangeInfo.type)
                    assertEquals(0f, node.rangeInfo.min, 0f)
                    assertEquals(8f, node.rangeInfo.max, 0f)
                    assertEquals(2f, node.rangeInfo.current, 0f)
                    val origin = IntArray(2).also(input::getLocationOnScreen)
                    val bounds = Rect().also(node::getBoundsInScreen)
                    val top = origin[1]
                    val extra = (10 * density).roundToInt()
                    assertEquals(Rect(origin[0] - extra, top, origin[0] + input.width + extra, top + bodyHeight), bounds)
                    assertTrue(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS in node.actionList)
                } finally { node.recycle() }
                assertFalse(input.progress(Float.NaN))
                assertTrue(input.progress(3.75f))
            }
            await("Owner accepts the requested whole level") {
                draftLevel() == 4 && input.currentLevel() == 4f
            }
            runOnDeviceMain {
                assertTrue(input.requestFocusFromTouch())
                assertSame(input, host.findFocus())
                assertTrue(host.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
                host.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
            }
            await("Physical Right decrements in RTL") {
                draftLevel() == 3 && input.currentLevel() == 3f
            }
            runOnDeviceMain {
                assertEquals(listOf(id, id), actions.filter { it == id })
                assertEquals(durable, getConfiguredFlacCompression(activity))
            }
        }

    private fun withEditableAudio(block: OnboardingPagerDeviceFixture.() -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = getRecorderPreferences(context)
        val key = PrefKey.PCM_SAMPLE_FORMAT
        val savedFormat = prefs.snapshotDurablePreferenceValue(key)
        val needsPcm16 = getConfiguredPcmSampleFormat(context) != PcmSampleFormat.PCM_16
        try {
            if (needsPcm16) assertTrue(prefs.edit().putInt(key, PcmSampleFormat.PCM_16.storageCode.toInt()).commit())
            withOnboardingPager(2, 360, 540, false, saved = restoredAudio, block = block)
        } finally {
            if (needsPcm16) assertTrue(prefs.edit().restoreDurablePreferenceValue(key, savedFormat).commit())
        }
    }

    private fun OnboardingPagerDeviceFixture.toggleAndPresent(): NativePage {
        val toggle = views().filterIsInstance<TextView>().single {
            it.isClickable && it.text.toString().substringBefore('\n') == activity.getString(R.string.output_compression)
        }
        assertTrue(toggle.performClick())
        // Apply the resulting owner publication while the held stream is still in this UI turn.
        return screen.page().also { window.present("onboarding", it) }
    }

    @Test fun previewRevokesActivePointerAndRetiredAudioSliderCannotChangeTheDraft() =
        withEditableAudio {
            val root = reveal()
            lateinit var input: View
            lateinit var id: String
            val down = SystemClock.uptimeMillis()
            var cancelledFrame = false
            runOnDeviceMain {
                input = root.input()
                id = root.tag as String
                assertTrue(touch(input, down, MotionEvent.ACTION_DOWN))
                val back = NativeOnboardingBack(screen, window::mountedOnboardingPager)
                assertTrue(back.start(BackEventCompat(0f, 0f, .4f, BackEventCompat.EDGE_LEFT)))
                assertFalse(input.progress(8f))
                back.cancel()
                host.postOnAnimation { cancelledFrame = true }
            }
            await("Predictive Back returned to the settled Audio page") {
                cancelledFrame && step == 2 && !model.moving && model.visible
            }
            val resumed = reveal()
            lateinit var oldInput: View
            lateinit var oldId: String
            lateinit var freshId: String
            var reversalDown = 0L
            runOnDeviceMain {
                oldInput = resumed.input()
                oldId = resumed.tag as String
                assertEquals(2f, oldInput.currentLevel(), 0f)
                touch(input, down, MotionEvent.ACTION_UP)
                assertEquals(2, draftLevel())
                assertTrue(actions.none { it.startsWith("level.") })

                reversalDown = SystemClock.uptimeMillis()
                assertTrue(touch(oldInput, reversalDown, MotionEvent.ACTION_DOWN))
                val off = toggleAndPresent()
                assertTrue(off.items.none { it.kind == "compression-slider" })
                assertFalse(oldInput.progress(7f))

                val on = toggleAndPresent()
                freshId = on.items.single { it.kind == "compression-slider" && it.enabled }.id
                assertNotEquals(oldId, freshId)
                assertTrue(freshId.startsWith("level."))
                java.util.UUID.fromString(freshId.removePrefix("level."))
            }

            val current = reveal()
            lateinit var currentInput: View
            runOnDeviceMain {
                currentInput = current.input()
                assertEquals(freshId, current.tag)
                assertFalse(touch(oldInput, reversalDown, MotionEvent.ACTION_UP))
                screen.action(oldId, "7")
                screen.action(id, "8")
                assertEquals(2, draftLevel())
                assertTrue(actions.none { it.startsWith("level.") })
                assertTrue(currentInput.progress(5f))
            }
            await("The reopened slider accepts a fresh request") {
                draftLevel() == 5 && currentInput.currentLevel() == 5f
            }
            runOnDeviceMain {
                val held = SystemClock.uptimeMillis()
                assertTrue(touch(currentInput, held, MotionEvent.ACTION_DOWN))
                val off = toggleAndPresent()
                assertTrue(off.items.none { it.kind == "compression-slider" })
                assertFalse(currentInput.isEnabled)
                assertFalse(currentInput.progress(7f))
                assertFalse(touch(currentInput, held, MotionEvent.ACTION_UP))
                screen.action(freshId, "7")
                assertEquals(5, draftLevel())
                assertEquals(listOf(freshId), actions.filter { it.startsWith("level.") })
            }
            await("The Audio body removes the retired slider after exit") {
                !current.isAttachedToWindow && views().none { it === current } &&
                    model.pages[2].items.none { it.kind == "compression-slider" }
            }
            runOnDeviceMain {
                assertFalse(currentInput.progress(7f))
                screen.action(freshId, "7")
                assertEquals(5, draftLevel())
                assertEquals(listOf(freshId), actions.filter { it.startsWith("level.") })
            }
        }
}
