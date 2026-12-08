package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeOnboardingBack
import app.smallthingz.nativecomponents.reverb.ClearanceDial
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeOnboardingClearanceDialTest {
    private fun View.setFit(value: Float) = performAccessibilityAction(android.R.id.accessibilityActionSetProgress,
        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) })

    private fun OnboardingPagerDeviceFixture.revealDial(): ClearanceDial {
        fun dial() = views().filterIsInstance<ClearanceDial>().singleOrNull()
        await("Active fit dial laid out") { dial()?.let { it.isFocusable && it.width > 0 && it.height > 0 } == true }
        lateinit var face: ClearanceDial
        runOnDeviceMain {
            face = requireNotNull(dial())
            val page = pageScroll()
            val bounds = Rect(0, 0, face.width, face.height)
            page.offsetDescendantRectToMyCoords(face, bounds)
            page.scrollTo(0, bounds.centerY() - page.height / 2)
        }
        await("Fit dial visible in the Audio page") { face.getGlobalVisibleRect(Rect()) }
        return face
    }

    @Test fun savedNumericFitEditorAppliesItsPendingValueToTheRestoredDial() {
        val curve = encodeSilenceGate(SilenceGateConfig(enabled = true, clearanceDb = 4.125f))
        val saved = Bundle().apply {
            putString("field", "clearance")
            putString("raw", "7.375")
            putString("curve", curve)
            putBundle("native_onboarding_draft", Bundle().apply {
                putBoolean("silence", true)
                putInt("audio_editor_version", 1)
                putString("curve", curve)
            })
        }
        withOnboardingPager(2, 360, 540, false, saved = saved) {
            runOnDeviceMain {
                val editor = requireNotNull(host.findViewWithTag<EditText>("field.clearance"))
                assertEquals("7.375", editor.text.toString())
                val done = views().filterIsInstance<TextView>().single {
                    it.isClickable && it.text.toString() == activity.getString(R.string.done)
                }
                assertTrue(done.isEnabled)
                assertTrue(done.performClick())
            }
            val face = revealDial()
            runOnDeviceMain {
                val node = face.createAccessibilityNodeInfo()
                try { assertEquals(7.375f, requireNotNull(node.rangeInfo).current, 0f) }
                finally { node.recycle() }
                val state = screen.saveState()
                assertNull(state.getString("field"))
                val draft = requireNotNull(state.getBundle("native_onboarding_draft"))
                assertEquals(7.375f, decodeSilenceGate(draft.getString("curve")).clearanceDb, 0f)
                assertTrue("field.apply" in actions)
            }
        }
    }

    @Test fun horizontalFitDragSurvivesDraftRebindAndLosesCaptureOnBack() {
        val saved = Bundle().apply {
            putBundle("native_onboarding_draft", Bundle().apply {
                putBoolean("silence", true)
                putInt("audio_editor_version", 1)
                putString("curve", encodeSilenceGate(SilenceGateConfig(enabled = true, clearanceDb = 6f)))
            })
        }
        withOnboardingPager(2, 360, 540, false, saved = saved) {
            val dial = revealDial()
            var down = SystemClock.uptimeMillis()
            val origin = IntArray(2)
            val hostOrigin = IntArray(2)
            val density = activity.resources.displayMetrics.density
            var scrollBefore = 0
            fun send(action: Int, offsetDp: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    origin[0] - hostOrigin[0] + dial.width / 2f + offsetDp * density,
                    origin[1] - hostOrigin[1] + dial.height / 2f, 0)
                try { host.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            fun publishedFit() = model.pages[2].items.single { it.id == "clearance.fit" }.value.toFloat()
            runOnDeviceMain {
                assertEquals(6f, publishedFit(), 0f)
                dial.getLocationOnScreen(origin)
                host.getLocationOnScreen(hostOrigin)
                scrollBefore = pageScroll().scrollY
                send(MotionEvent.ACTION_DOWN, 0)
                assertTrue(actions.isEmpty())
                send(MotionEvent.ACTION_MOVE, 15)
            }
            await("First drag event reached the draft and rebound") { publishedFit() > 6f }
            var first = 0f
            runOnDeviceMain {
                first = publishedFit()
                assertSame(dial, host.findViewWithTag<View>("clearance.fit"))
                send(MotionEvent.ACTION_MOVE, 21)
            }
            await("Same physical pointer changed the rebound dial") { publishedFit() > first }
            runOnDeviceMain {
                assertEquals(listOf("clearance.fit", "clearance.fit"), actions)
                assertEquals(2, pager.settledPage)
                assertEquals(0f, pager.currentPageOffsetFraction, 0f)
                assertEquals(scrollBefore, pageScroll().scrollY)
                val back = NativeOnboardingBack(screen, window::mountedOnboardingPager)
                assertTrue(back.start(BackEventCompat(0f, 0f, .2f, BackEventCompat.EDGE_LEFT)))
                back.cancel()
            }
            await("Cancelled preview returns fit input") { dial.isFocusable }
            runOnDeviceMain {
                send(MotionEvent.ACTION_MOVE, 28)
                send(MotionEvent.ACTION_UP, 28)
                assertEquals(listOf("clearance.fit", "clearance.fit"), actions)
                val before = publishedFit()
                down = SystemClock.uptimeMillis()
                send(MotionEvent.ACTION_DOWN, 0)
                window.setControlsSuppressed(true)
                assertFalse(dial.isFocusable)
                assertFalse(dial.setFit(before + 1f))
                window.setControlsSuppressed(false)
                send(MotionEvent.ACTION_MOVE, 15)
                send(MotionEvent.ACTION_UP, 15)
                assertEquals(listOf("clearance.fit", "clearance.fit"), actions)
                assertEquals(before, publishedFit(), 0f)
                assertTrue(dial.setFit(before + 1f))
            }
        }
    }

    @Test fun restoredFitRefitsOnlyTheHistogramForTheActiveInput() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val input = readSilenceCalibrationInput(context)
        val config = SilenceGateConfig(enabled = true, clearanceDb = 4.125f)
        val peaks = List(SILENCE_GRAPH_BINS) { -72f + it % 5 }
        for (matching in listOf(true, false)) {
            val sample = if (matching) input else input.copy(sampleRate = if (input.sampleRate == 48000) 44100 else 48000)
            val histogram = encodeSilenceCalibrationHistogram(SilenceCalibrationHistogram(sample, sample.sampleRate, peaks))
            val saved = Bundle().apply {
                putBundle("native_onboarding_draft", Bundle().apply {
                    putBoolean("silence", true)
                    putInt("audio_editor_version", 1)
                    putString("curve", encodeSilenceGate(config))
                    putString("histogram", histogram)
                })
            }
            withOnboardingPager(2, 360, 540, false, saved = saved) {
                val dial = revealDial()
                runOnDeviceMain {
                    val node = dial.createAccessibilityNodeInfo()
                    try { assertEquals(4.125f, requireNotNull(node.rangeInfo).current, 0f) }
                    finally { node.recycle() }
                    assertTrue(dial.setFit(8.25f))
                    val draft = requireNotNull(screen.saveState().getBundle("native_onboarding_draft"))
                    val points = if (matching) sampledSilenceCurve(peaks, minOf(SILENCE_MAX_HZ, input.sampleRate / 2), 8.25f)
                        else config.points
                    assertEquals(config.copy(clearanceDb = 8.25f, points = points), decodeSilenceGate(draft.getString("curve")))
                    assertEquals(histogram, draft.getString("histogram"))
                    assertEquals(listOf("clearance.fit"), actions)
                }
            }
        }
    }

    @Test fun audioPageFitsDraftAndRejectsPreviewOffPageAndRetiredActions() =
        withOnboardingPager(1, 360, 540, false) {
            fun dial() = views().filterIsInstance<ClearanceDial>().singleOrNull()
            fun footer(id: String) = requireNotNull(host.findViewWithTag<View>(id))
            fun toggle() = views().filterIsInstance<TextView>().single {
                it.isClickable && it.text.toString().substringBefore('\n') == activity.getString(R.string.silence_title)
            }
            fun silenceOn() = model.pages[2].items.single { it.id == "silence" }.checked
            fun curve() = decodeSilenceGate(requireNotNull(screen.saveState()
                .getBundle("native_onboarding_draft")?.getString("curve")))

            runOnDeviceMain { assertTrue(footer("next").performClick()) }
            await("Audio page is idle") { step == 2 && model.visible && !model.moving && footer("finish").isEnabled }
            runOnDeviceMain { if (silenceOn()) assertTrue(toggle().performClick()) }
            await("Silence off removes fit") { !silenceOn() && dial() == null }
            runOnDeviceMain { assertTrue(toggle().performClick()) }
            val retained = revealDial()
            var db = 0f
            runOnDeviceMain {
                val node = retained.createAccessibilityNodeInfo()
                try {
                    val range = requireNotNull(node.rangeInfo)
                    assertTrue(node.contentDescription.toString().contains(activity.getString(R.string.silence_fit_description)))
                    assertEquals(SILENCE_MIN_CLEARANCE_DB, range.min, 0f)
                    assertEquals(SILENCE_MAX_CLEARANCE_DB, range.max, 0f)
                    assertTrue(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS in node.actionList)
                    db = if (range.current == 7.375f) 5.625f else 7.375f
                } finally { node.recycle() }
                assertTrue(retained.setFit(db))
            }
            await("Continuous fit value is published by the same draft") {
                dial() === retained && model.pages[2].items.single { it.id == "clearance.fit" }.value == db.toString()
            }
            runOnDeviceMain {
                assertEquals(db, curve().clearanceDb, 0f)
                val press = model.pages[2].items.single { it.id == "calibration.press" }
                assertEquals("idle", press.value)
                assertNull(press.calibrationSampleId)
                assertNull(press.calibrationProgress)
                val back = NativeOnboardingBack(screen, window::mountedOnboardingPager)
                assertTrue(back.start(BackEventCompat(0f, 0f, .4f, BackEventCompat.EDGE_LEFT)))
                assertFalse(retained.isFocusable)
                assertFalse(retained.setFit(db + 1f))
                back.cancel()
            }
            await("Audio page recovers after cancelled preview") { retained.isFocusable && footer("back").isEnabled }
            runOnDeviceMain { assertTrue(footer("back").performClick()) }
            await("Buffers settled") { step == 1 && !model.moving }
            runOnDeviceMain {
                assertFalse(retained.setFit(db + 1f))
                assertTrue(footer("next").performClick())
            }
            await("Same fit dial returns on Audio") { step == 2 && dial() === retained && retained.isFocusable }
            runOnDeviceMain {
                assertEquals(db, curve().clearanceDb, 0f)
                assertTrue(toggle().performClick())
            }
            await("Retired fit dial detached") { !retained.isAttachedToWindow && dial() == null }
            runOnDeviceMain {
                assertFalse(retained.setFit(db + 1f))
                assertEquals(db, curve().clearanceDb, 0f)
                assertEquals(1, actions.count { it == "clearance.fit" })
            }
        }
}
