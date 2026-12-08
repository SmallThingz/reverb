package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeSettingsCurve

import app.smallthingz.nativecomponents.reverb.NativeCalibrationPressButton

import app.smallthingz.nativecomponents.reverb.NativeOnboardingBack
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeOnboardingCalibrationWindowTest {
    private val config = SilenceGateConfig(enabled = true, clearanceDb = 4.25f)

    private fun savedAudio() = Bundle().apply {
        putBundle("native_onboarding_draft", Bundle().apply {
            putBoolean("silence", true)
            putInt("audio_editor_version", 1)
            putString("curve", encodeSilenceGate(config))
            putString("histogram", null)
        })
    }

    private fun OnboardingPagerDeviceFixture.savedCurve() =
        decodeSilenceGate(requireNotNull(screen.saveState().getBundle("native_onboarding_draft")).getString("curve"))

    private fun OnboardingPagerDeviceFixture.reveal(id: String) {
        await("$id mounted and active") {
            host.findViewWithTag<View>(id)?.let { it.isEnabled && it.width > 0 && it.height > 0 } == true
        }
        runOnDeviceMain {
            val view = requireNotNull(host.findViewWithTag<View>(id))
            val page = pageScroll()
            val rect = Rect(0, 0, view.width, view.height)
            page.offsetDescendantRectToMyCoords(view, rect)
            page.scrollTo(0, rect.centerY() - page.height / 2)
        }
        await("$id visible") { host.findViewWithTag<View>(id)?.getGlobalVisibleRect(Rect()) == true }
    }

    @Test fun graphEditsTheUnsampledDraftAndRejectsStaleAndCoveredInput() =
        withOnboardingPager(2, 360, 540, true, saved = savedAudio()) {
            reveal("curve.graph")
            runOnDeviceMain {
                val graph = requireNotNull(host.findViewWithTag<NativeSettingsCurve>("curve.graph"))
                val before = requireNotNull(model.pages[2].items.single { it.id == "curve.graph" }.curve)
                assertEquals(config.points, before.points)
                assertNull(before.peaks)
                assertEquals(1, before.selected)
                assertTrue(graph.contentDescription.startsWith(activity.getString(R.string.silence_graph_description)))
                val change = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                assertTrue(graph.performAccessibilityAction(change, null))
                val edited = savedCurve()
                assertEquals(config.copy(points = config.points.mapIndexed { i, p ->
                    if (i == 1) p.copy(db = p.db - 1) else p
                }), edited)
                screen.action("curve.graph", "${before.revision}:1:${config.points[1].hz}:-4")
                assertEquals(edited, savedCurve())
                val back = NativeOnboardingBack(screen, window::mountedOnboardingPager)
                assertTrue(back.start(BackEventCompat(0f, 0f, .4f, BackEventCompat.EDGE_LEFT)))
                assertFalse(graph.performAccessibilityAction(change, null))
                back.cancel()
            }
            lateinit var retired: NativeSettingsCurve
            await("same graph regains input") { host.findViewWithTag<View>("curve.graph")?.isEnabled == true }
            runOnDeviceMain {
                val graph = requireNotNull(host.findViewWithTag<NativeSettingsCurve>("curve.graph"))
                assertTrue(graph.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
                assertEquals(2, screen.saveState().getInt("point"))
                retired = graph
                screen.action("silence", "")
            }
            await("disabled Skip Silence removes the graph and sampler") {
                host.findViewWithTag<View>("curve.graph") == null && host.findViewWithTag<View>("calibration.press") == null
            }
            runOnDeviceMain {
                // Key RIGHT succeeded on this exact leaf just before the slot was removed.
                val point = screen.saveState().getInt("point")
                assertFalse(retired.isAttachedToWindow)
                assertFalse(retired.isFocusable || retired.isClickable || retired.isEnabled)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, retired.importantForAccessibility)
                assertFalse(retired.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
                assertEquals(point, screen.saveState().getInt("point"))
            }
        }

    @Test fun scrolledGraphCancelsThenCommitsAnEndpointDragThroughThePager() =
        withOnboardingPager(2, 320, 420, false, saved = savedAudio()) {
            reveal("curve.graph")
            runOnDeviceMain {
                val graph = requireNotNull(host.findViewWithTag<NativeSettingsCurve>("curve.graph"))
                val graphAt = IntArray(2).also(graph::getLocationOnScreen)
                val hostAt = IntArray(2).also(host::getLocationOnScreen)
                val x = graphAt[0] - hostAt[0] + graph.width - 16f * graph.resources.displayMetrics.density
                val y = graphAt[1] - hostAt[1] + graph.height * .54f
                fun drag(terminal: Int) {
                    val down = SystemClock.uptimeMillis()
                    fun send(action: Int, dy: Float, elapsed: Long) {
                        val e = MotionEvent.obtain(down, down + elapsed, action, x, y + dy, 0)
                        try { assertTrue(host.dispatchTouchEvent(e)) } finally { e.recycle() }
                    }
                    send(MotionEvent.ACTION_DOWN, 0f, 0)
                    send(MotionEvent.ACTION_MOVE, -graph.height / 6f, 24)
                    assertEquals(config, savedCurve())
                    send(terminal, -graph.height / 6f, 48)
                }
                drag(MotionEvent.ACTION_CANCEL)
                assertEquals(config, savedCurve())
                drag(MotionEvent.ACTION_UP)
                val edited = savedCurve().points
                assertEquals(config.points.dropLast(1), edited.dropLast(1))
                assertEquals(config.points.last().hz, edited.last().hz)
                assertTrue(edited.last().db > config.points.last().db)
                assertEquals(2, step)
            }
        }

    @Test fun pressOwnsOneSampleAcrossTapProgressCancellationAndPageLoss() =
        withOnboardingPager(2, 360, 540, false, saved = savedAudio()) {
            reveal("calibration.press")
            runOnDeviceMain {
                val button = requireNotNull(host.findViewWithTag<NativeCalibrationPressButton>("calibration.press"))
                val graph = requireNotNull(host.findViewWithTag<NativeSettingsCurve>("curve.graph"))
                val fit = requireNotNull(host.findViewWithTag<View>("clearance.fit"))
                assertEquals(button.top, fit.top)
                assertEquals(button.bottom, fit.bottom)
                assertTrue(graph.bottom <= button.top)
                assertTrue(button.contentDescription.contains(activity.getString(R.string.silence_calibration_hint)))
                fun publish(): NativeItem {
                    val page = screen.page()
                    window.present("onboarding", page)
                    assertSame(button, host.findViewWithTag<View>("calibration.press"))
                    return page.items.single { it.id == "calibration.press" }
                }
                fun touch(start: Long, event: Int, elapsed: Long = 0) {
                    val motion = MotionEvent.obtain(start, start + elapsed, event, button.width * .5f, button.height * .5f, 0)
                    try { button.dispatchTouchEvent(motion) } finally { motion.recycle() }
                }
                // Keep this sequence on Main. No service connection can return PCM between the
                // press, its conversion, and cancellation; the real owner supplies each sample ID.
                try {
                    val start = SystemClock.uptimeMillis()
                    touch(start, MotionEvent.ACTION_DOWN)
                    val held = publish()
                    assertEquals("holding", held.value)
                    val first = requireNotNull(held.calibrationSampleId)
                    assertEquals(activity.getString(R.string.silence_release_to_finish), button.text.toString())
                    assertFalse(graph.isEnabled)
                    touch(start, MotionEvent.ACTION_UP, 32)
                    val timed = publish()
                    assertEquals("timed", timed.value)
                    assertEquals(first, timed.calibrationSampleId)
                    assertEquals(activity.getString(R.string.cancel), button.text.toString())
                    val info = button.createAccessibilityNodeInfo()
                    try { assertEquals(requireNotNull(timed.calibrationProgress), requireNotNull(info.rangeInfo).current, 0f) }
                    finally { info.recycle() }
                    val page = screen.page()
                    val pagerModel = requireNotNull(page.onboardingPager)
                    val material = button.background
                    // Vary only the reading. The mounted route, sample ID, palette and face stay live.
                    fun indicator(progress: Float): Int {
                        fun reading(items: List<NativeItem>) = items.map {
                            if (it.id == timed.id) it.copy(calibrationProgress = progress) else it
                        }
                        window.present("onboarding", page.copy(items = reading(page.items),
                            onboardingPager = pagerModel.copy(pages = pagerModel.pages.map {
                                it.copy(items = reading(it.items))
                            })))
                        assertSame(material, button.background)
                        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                        return try {
                            val canvas = Canvas(pixel)
                            canvas.translate(-button.width * .625f, -button.height * .25f)
                            button.draw(canvas)
                            pixel.getPixel(0, 0)
                        } finally { pixel.recycle() }
                    }
                    assertNotEquals(indicator(.25f), indicator(.85f))
                    publish()
                    assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertNull(publish().calibrationSampleId)

                    val secondDown = SystemClock.uptimeMillis()
                    touch(secondDown, MotionEvent.ACTION_DOWN)
                    val second = requireNotNull(publish().calibrationSampleId)
                    assertNotEquals(first, second)
                    // Framework click cannot consume a physical press. Only its own cancellation retires it.
                    assertFalse(button.performClick())
                    val stillHeld = publish()
                    assertEquals("holding", stillHeld.value)
                    assertEquals(second, stillHeld.calibrationSampleId)
                    touch(secondDown, MotionEvent.ACTION_CANCEL, 16)
                    assertNull(publish().calibrationSampleId)
                    assertTrue(button.performClick())
                    val replacement = requireNotNull(publish().calibrationSampleId)
                    assertNotEquals(second, replacement)
                    touch(secondDown, MotionEvent.ACTION_UP, 32)
                    assertEquals(replacement, publish().calibrationSampleId)
                    assertTrue(screen.back())
                    assertNull(publish().calibrationSampleId)
                    assertFalse(button.performClick())
                    assertEquals(config, savedCurve())
                } finally {
                    screen.stop()
                }
            }
        }

    @Test fun releasedHoldWithNoAudioFramesEndsTheHeldSample() =
        withOnboardingPager(2, 360, 540, false, saved = savedAudio()) {
            reveal("calibration.press")
            runOnDeviceMain {
                val button = requireNotNull(host.findViewWithTag<NativeCalibrationPressButton>("calibration.press"))
                val start = SystemClock.uptimeMillis()
                fun touch(action: Int, elapsed: Long) {
                    val event = MotionEvent.obtain(start, start + elapsed, action, button.width / 2f, button.height / 2f, 0)
                    try { button.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                touch(MotionEvent.ACTION_DOWN, 0)
                val page = screen.page()
                assertEquals("holding", page.items.single { it.id == "calibration.press" }.value)
                window.present("onboarding", page)
                touch(MotionEvent.ACTION_UP, ViewConfiguration.getLongPressTimeout().toLong() + 1)
            }
            await("held release rejected before the first audio frame") {
                model.pages[2].items.any {
                    it.id == "calibration.error" && it.label == activity.getString(R.string.silence_calibration_too_short)
                } && model.pages[2].items.single { it.id == "calibration.press" }.calibrationSampleId == null
            }
            runOnDeviceMain { assertEquals(config, savedCurve()) }
        }

    @Test fun restoredNumericPointEditorsApplyToTheSameKnotThenReturnToTheGraph() {
        for ((field, raw) in listOf("cutoff" to "-39", "frequency" to "240")) {
            val saved = savedAudio().apply {
                putString("field", field)
                putString("raw", raw)
                putString("curve", encodeSilenceGate(config))
                putInt("point", 1)
            }
            withOnboardingPager(2, 360, 540, false, saved = saved) {
                runOnDeviceMain {
                    val editor = requireNotNull(host.findViewWithTag<EditText>("field.$field"))
                    assertEquals(raw, editor.text.toString())
                    val done = views().filterIsInstance<TextView>().single {
                        it.isClickable && it.text.toString() == activity.getString(R.string.done)
                    }
                    assertTrue(done.performClick())
                }
                reveal("curve.graph")
                runOnDeviceMain {
                    val graph = requireNotNull(model.pages[2].items.single { it.id == "curve.graph" }.curve)
                    val expected = config.points.mapIndexed { i, p ->
                        if (i != 1) p else if (field == "cutoff") p.copy(db = -39) else p.copy(hz = 240)
                    }
                    assertEquals(1, graph.selected)
                    assertEquals(expected, graph.points)
                    assertEquals(config.copy(points = expected), savedCurve())
                    assertNull(screen.saveState().getString("field"))
                }
            }
        }
    }
}
