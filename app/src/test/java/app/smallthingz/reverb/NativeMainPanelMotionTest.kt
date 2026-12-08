package app.smallthingz.reverb

import android.app.Application
import android.view.MotionEvent
import android.view.ViewConfiguration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeMainPanelMotionTest {
    private fun panels(test: NativeMotionHostFixture.(String) -> Unit) {
        for (route in listOf("settings", "library")) NativeMotionHostFixture().use { it.test(route) }
    }

    private fun NativeMotionHostFixture.pull(route: String, action: Int, distance: Float) {
        touch.one(action, 40f, if (route == "settings") 200f + distance else 800f - distance)
    }
    private fun NativeMotionHostFixture.cross(route: String, extra: Float) =
        pull(route, MotionEvent.ACTION_MOVE, ViewConfiguration.get(activity).scaledTouchSlop + extra)

    @Test fun closeTakeoverSamplesAtSlopAndRetainsThePhysicalDelta() = panels { route ->
        open(route); settle(); back(); frame(.5f)
        pull(route, MotionEvent.ACTION_DOWN, 0f)
        frame(.7f)
        val held = pose
        cross(route, 2f)
        assertEquals(held + .002f, pose, .0001f)
        pull(route, MotionEvent.ACTION_UP, 240f)
        settle()
        assertEquals(route, routes.current)
        assertEquals(2, navigationCount)
    }

    @Test fun canceledPartialPullCanBeRetakenReversedAndCanceled() = panels { route ->
        pull(route, MotionEvent.ACTION_DOWN, 0f); cross(route, 52f)
        pull(route, MotionEvent.ACTION_CANCEL, 0f); frame(.25f)
        pull(route, MotionEvent.ACTION_DOWN, 0f); frame(.5f)
        val held = pose
        cross(route, 2f); assertEquals(held + .002f, pose, .0001f)
        cross(route, 22f); cross(route, 12f); assertEquals(held + .012f, pose, .0001f)
        pull(route, MotionEvent.ACTION_CANCEL, 0f); settle()
        assertFalse(motion.moving); assertNull(animator); assertEquals("home", routes.current)
    }

    @Test fun fullyClosedPullStartsAtZeroBeforeAndAfterCompletedBack() = panels { route ->
        repeat(2) {
            pull(route, MotionEvent.ACTION_DOWN, 0f); cross(route, 2f)
            assertEquals(.002f, pose, .0001f)
            pull(route, MotionEvent.ACTION_UP, 10f); settle()
            assertEquals("home", routes.current)
            open(route); settle(); back(); settle()
        }
    }

    @Test fun fullyClosedRevealKeepsZeroDefaultAndClearsPriorBackCompletion() = panels { route ->
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        val handoffs = mutableListOf<Float>()
        val preview = motion.preview
        motion.preview = { target ->
            if (target == route) handoffs += pose
            preview(target)
        }

        pull(route, MotionEvent.ACTION_DOWN, 0f)
        cross(route, 2f)
        assertEquals(listOf(0f), handoffs)
        assertEquals(.002f, pose, 1e-6f)
        pull(route, MotionEvent.ACTION_UP, slop + 2f)
        settle()
        assertEquals(listOf("home"), routes.snapshot())
        assertEquals(0, navigationCount)

        open(route)
        settle()
        hardwareBack()
        assertTrue(motion.closingToHome)
        assertEquals(route, routes.current)
        settle()
        assertEquals(listOf("home"), routes.snapshot())
        assertEquals(0f, pose, 0f)

        pull(route, MotionEvent.ACTION_DOWN, 0f)
        cross(route, 2f)
        assertEquals(listOf(0f, 0f), handoffs)
        assertEquals(.002f, pose, 1e-6f)
        cross(route, 202f)
        assertEquals(.202f, pose, 1e-6f)
        pull(route, MotionEvent.ACTION_UP, slop + 202f)
        assertEquals(listOf("home", route), routes.snapshot())
        settle()
        // Give any callback left by the prior Back another full settlement interval to run.
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            .idleFor(300, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals(1f, pose, 0f)
        assertEquals(listOf("home", route), routes.snapshot())
        assertEquals(2, navigationCount)
        assertFalse(motion.moving)
        assertNull(animator)
    }

    @Test fun predictiveBackTakesOpeningPoseAndDisownsOldAnimator() = panels { route ->
        open(route); frame(.4f)
        val held = pose
        val retired = animator
        startBack(); motion.progressBack(0f); assertEquals(held, pose, 0f)
        motion.progressBack(.5f); assertEquals(held / 2, pose, .0001f)
        motion.progressBack(.2f); assertEquals(held * .8f, pose, .0001f)
        assertFalse(checkNotNull(retired).isRunning); assertEquals(route, routes.current)
    }

    @Test fun ordinaryBackDuringOpeningClosesOnceAtHeldPose() = panels { route ->
        open(route); frame(.45f); val held = pose
        hardwareBack(); assertEquals(held, pose, .0001f)
        settle(); assertEquals("home", routes.current); assertFalse(motion.moving)
    }

    @Test fun repeatedRoutePopHasOnlyOneCommitAndNoNewAnimation() = panels { route ->
        open(route); settle(); hardwareBack(); frame(.35f)
        val closing = animator
        val held = pose
        assertTrue(motion.closingToHome)
        hardwareBack()
        assertSame(closing, animator); assertEquals(held, pose, 0f)
        settle(); assertEquals(listOf("home"), routes.snapshot()); assertNull(animator)
    }

    @Test fun fullyOpenBackAnchorsNonzeroInitialEvent() = panels { route ->
        open(route); settle(); startBack(.4f); motion.progressBack(.4f)
        assertEquals(1f, pose, 0f)
        motion.progressBack(.7f); assertEquals(.5f, pose, .0001f)
    }

    @Test fun openingBackAnchorsNonzeroRawEventAndCanReverseBelowStart() = panels { route ->
        open(route); frame(.4f); val held = pose
        startBack(.4f); motion.progressBack(.4f); assertEquals(held, pose, .0001f)
        motion.progressBack(.7f); assertEquals(held * .5f, pose, .0001f)
        motion.progressBack(.2f); assertEquals(1f - (1f - held) * .5f, pose, .0001f)
    }

    private fun cancel(route: String, progress: Float?) = NativeMotionHostFixture().use {
        it.open(route); it.frame(.4f); it.startBack()
        if (progress != null) it.motion.progressBack(progress)
        val released = it.pose
        it.motion.cancelBack(); assertEquals(released, it.pose, .0001f)
        it.settle(); assertEquals(1f, it.pose, 0f)
        assertEquals(route, it.routes.current); assertNull(it.animator)
    }
    @Test fun libraryCancelCannotResurrectInterruptedOpening() = cancel("library", .5f)
    @Test fun settingsCancelReturnsFromItsHeldPose() = cancel("settings", .5f)
    @Test fun cancelBeforeFirstProgressReleasesGestureOwnership() = cancel("library", null)

    @Test fun routeCloseRevokesPredictiveUpdatesAndReopenRetargetsClosingPose() = panels { route ->
        open(route); frame(.6f); startBack(); motion.progressBack(.25f); val held = pose
        back(); motion.progressBack(.9f); assertEquals(held, pose, .0001f)
        frame(.4f); val closing = pose
        assertTrue(closing in 0f..held)
        open(route); assertEquals(closing, pose, .0001f)
        frame(.5f); assertTrue(pose > closing)
        back(); settle(); assertNull(animator)
    }

    @Test fun zeroScaleAfterTakeoverSnapsBothEndpoints() = panels { route ->
        open(route); frame(.5f); startBack()
        // Android exposes the scale setter as a hidden API on the host-test SDK.
        val setter = android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
        val original = android.animation.ValueAnimator.getDurationScale()
        try {
            setter.isAccessible = true
            setter.invoke(null, 0f)
            back(); assertFalse(motion.moving); assertNull(animator)
            open(route); assertFalse(motion.moving); assertNull(animator)
        } finally { setter.invoke(null, original) }
    }

    @Test fun homePullCommitsTheLastPaintedMoveNotNewDistanceOnLift() {
        for (route in listOf("settings", "library")) {
            for ((move, lift) in listOf(.10f to .14f, .14f to .10f, .10f to .10f, .14f to .14f)) {
                NativeMotionHostFixture().use { f ->
                    val host = f.motion
                    assertTrue(host.isAttachedToWindow && host.hasWindowFocus())
                    val height = host.height
                    assertEquals(1000, height)
                    val slop = ViewConfiguration.get(f.activity).scaledTouchSlop
                    val blue = android.graphics.Color.BLUE
                    val red = android.graphics.Color.RED
                    val green = android.graphics.Color.GREEN
                    host.content.setBackgroundColor(red)
                    val preview = host.recordContent()
                    host.content.setBackgroundColor(blue)
                    host.preview = { requested -> assertEquals(route, requested); preview }
                    host.navigate = { requested ->
                        assertEquals(route, requested)
                        f.open(requested)
                        host.content.setBackgroundColor(green)
                    }
                    val strip = android.graphics.Bitmap.createBitmap(1, height, android.graphics.Bitmap.Config.ARGB_8888)
                    try {
                        f.pull(route, MotionEvent.ACTION_DOWN, 0f)
                        f.pull(route, MotionEvent.ACTION_MOVE, slop + height * move)
                        assertEquals(listOf("home"), f.routes.snapshot())
                        assertTrue(host.moving)
                        host.draw(android.graphics.Canvas(strip))
                        val settings = route == "settings"
                        val commit = move > .12f
                        val scrimStart = java.lang.Math.round(58f * host.resources.displayMetrics.density)
                        val top = minOf(height / 20, scrimStart / 2)
                        assertTrue(top in 0 until scrimStart)
                        assertEquals(if (settings) red else blue, strip.getPixel(0, top))
                        assertEquals(if (settings) blue else red, strip.getPixel(0, height * 19 / 20))
                        fun checkLayer(y: Int, panel: Boolean) {
                            val color = strip.getPixel(0, y)
                            if (panel || settings) assertEquals(if (panel) red else blue, color)
                            else {
                                // Library dims exposed Home below its stationary header. Check the
                                // backing plane here; exact material coverage is a separate oracle.
                                assertEquals(255, android.graphics.Color.alpha(color))
                                assertTrue(android.graphics.Color.blue(color) > android.graphics.Color.red(color) &&
                                    android.graphics.Color.blue(color) > android.graphics.Color.green(color))
                            }
                        }
                        val edge = java.lang.Math.round(height * (if (settings) move else 1f - move))
                        checkLayer(edge - 2, settings)
                        checkLayer(edge + 2, !settings)
                        checkLayer(if (settings) height * 12 / 100 else height * 88 / 100, commit)

                        f.pull(route, MotionEvent.ACTION_UP, slop + height * lift)
                        f.settle()
                        assertFalse(host.moving)
                        assertEquals(if (commit) listOf("home", route) else listOf("home"), f.routes.snapshot())
                        assertEquals(if (commit) 1 else 0, f.navigationCount)
                        strip.eraseColor(android.graphics.Color.TRANSPARENT)
                        host.draw(android.graphics.Canvas(strip))
                        assertEquals(if (commit) green else blue, strip.getPixel(0, height / 2))
                    } finally { strip.recycle() }
                }
            }
        }
    }
}
