package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.animation.ValueAnimator
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.activity.BackEventCompat
import app.smallthingz.reverb.*
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryPredictiveBackTest {
    private fun library(block: NativeMotionHostFixture.() -> Unit) = NativeMotionHostFixture().use {
        it.open("library")
        it.settle()
        it.block()
    }

    private fun NativeMotionHostFixture.gesture(progress: Float, edge: Int = BackEventCompat.EDGE_LEFT) {
        motion.startBack("library", edge)
        motion.progressBack(progress)
    }

    private fun NativeMotionHostFixture.assertLibraryIdle() {
        assertEquals(listOf("home", "library"), routes.snapshot())
        assertEquals(1f, pose, 0f)
        assertFalse(motion.moving)
        assertNull(animator)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, motion.content.importantForAccessibility)
    }

    @Test fun deniedPreviewCannotAcquireContentOrAcceptLateProgress() = library {
        motion.startBack(null, BackEventCompat.EDGE_LEFT)
        motion.progressBack(.9f)
        motion.cancelBack()
        assertLibraryIdle()
    }

    @Test fun cancelAtEitherEndpointOrBeforeFirstFrameKeepsLibrary() {
        for (progress in listOf(0f, .6f, 1f)) library {
            gesture(progress)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, motion.content.importantForAccessibility)
            assertEquals(1f - progress, pose, .0001f)
            motion.cancelBack()
            settle()
            assertLibraryIdle()
            motion.cancelBack()
            motion.progressBack(.8f)
            assertLibraryIdle()
        }
    }

    @Test fun smoothCancellationOwnsOneAnimatorDespiteLateCancelAndProgress() = library {
        gesture(.6f, BackEventCompat.EDGE_RIGHT)
        motion.cancelBack()
        val original = checkNotNull(animator)
        assertEquals(.4f, pose, .0001f)
        frame(.5f)
        val held = pose
        assertTrue(held > .4f && held < 1f)
        motion.cancelBack()
        motion.progressBack(.95f)
        assertSame(original, animator)
        assertEquals(held, pose, 0f)
        settle()
        assertLibraryIdle()
    }

    @Test fun restartSamplesTheReleasedPoseAndMapsBothSidesOfRawAnchor() = library {
        gesture(.6f)
        motion.cancelBack()
        frame(.5f)
        val held = pose
        val obsolete = checkNotNull(animator)
        motion.startBack("library", BackEventCompat.EDGE_RIGHT, .4f)
        assertFalse(obsolete.isRunning)
        assertNull(animator)
        for ((raw, expected) in listOf(.4f to held, .7f to held * .5f, .2f to (1f - (1f - held) * .5f),
            0f to 1f, 1f to 0f)) {
            motion.progressBack(raw)
            assertEquals(expected, pose, .0001f)
        }
        hardwareBack()
        settle()
        assertEquals(listOf("home"), routes.snapshot())
        assertFalse(motion.moving)
        assertNull(animator)
    }

    @Test fun restartedGestureAtRawEndpointRemainsFiniteAndCommitFinishes() = library {
        gesture(.6f)
        val held = pose
        assertEquals(1f - .6f, held, 0f)
        motion.cancelBack()
        val rollback = checkNotNull(animator)

        startBack(raw = 1f)
        motion.progressBack(1f)
        assertTrue(pose.isFinite())
        assertEquals(held, pose, 0f)
        assertFalse(rollback.isRunning)
        assertNull(animator)

        var commits = 0
        assertTrue(commitBack { commits++ })
        assertTrue(motion.closingToHome)
        assertEquals(held, pose, 0f)
        frame(.5f)
        assertTrue(pose > 0f && pose < held)
        assertEquals(0, commits)
        assertEquals(listOf("home", "library"), routes.snapshot())
        settle()
        assertEquals(0f, pose, 0f)
        assertEquals(1, commits)
        assertEquals(listOf("home"), routes.snapshot())
        assertFalse(motion.moving)
        assertNull(animator)
    }

    @Test fun repeatedCancelAndRestartAtRawEndpointsLeaveOnlyTheNewestOwner() = library {
        gesture(.8f)
        for (raw in listOf(0f, .4f, 1f)) {
            motion.cancelBack()
            frame(.25f)
            val held = pose
            val obsolete = checkNotNull(animator)
            motion.startBack("library", BackEventCompat.EDGE_RIGHT, raw)
            motion.progressBack(raw)
            assertEquals(held, pose, 0f)
            assertFalse(obsolete.isRunning)
            assertNull(animator)
            motion.progressBack(.5f)
            assertTrue(pose.isFinite())
            assertTrue(motion.moving)
            assertEquals("library", routes.current)
        }
        motion.cancelBack()
        settle()
        assertLibraryIdle()
    }

    @Test fun ordinaryBackDuringRollbackCommitsOnceFromReleasedPose() = library {
        gesture(.6f)
        motion.cancelBack()
        frame(.4f)
        val held = pose
        hardwareBack()
        val close = checkNotNull(animator)
        assertTrue(motion.closingToHome)
        assertEquals(held, pose, .0001f)
        assertEquals(listOf("home", "library"), routes.snapshot())
        motion.progressBack(.9f)
        motion.cancelBack()
        hardwareBack()
        assertSame(close, animator)
        assertEquals(held, pose, .0001f)
        settle()
        assertEquals(listOf("home"), routes.snapshot())
        assertFalse(motion.moving)
        assertNull(animator)
    }

    @Test fun replacementBeforeCleanupCannotBeClearedByTheOldAnimator() = library {
        gesture(.6f)
        motion.cancelBack()
        val obsolete = checkNotNull(animator)
        gesture(.3f, BackEventCompat.EDGE_RIGHT)
        assertEquals(.4f * .7f, pose, .0001f)
        assertFalse(obsolete.isRunning)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertTrue(motion.moving)
        motion.progressBack(.4f)
        assertEquals(.4f * .6f, pose, .0001f)
        motion.cancelBack()
        settle()
        assertLibraryIdle()
    }

    @Test fun releaseOfAReplacedOpeningDoesNotCommitItsRetiredOwner() = library {
        back()
        frame(.4f)
        val closing = checkNotNull(animator)
        val held = pose
        open("library")
        assertFalse(closing.isRunning)
        assertEquals(held, pose, .0001f)
        settle()
        assertLibraryIdle()
        assertEquals(2, navigationCount)
    }

    @Test fun lifecycleRetirementDuringTrackingOrRollbackRevokesFramesAndLateCallbacks() {
        for (cancelFirst in listOf(false, true)) library {
            gesture(.6f)
            if (cancelFirst) motion.cancelBack()
            val old = animator
            motion.retire()
            assertNull(animator)
            assertFalse(motion.moving)
            assertFalse(old?.isRunning == true)
            val released = pose
            motion.progressBack(.95f)
            motion.cancelBack()
            assertEquals(released, pose, 0f)
            assertEquals(listOf("home", "library"), routes.snapshot())
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, motion.content.importantForAccessibility)
            gesture(.25f)
            assertTrue(motion.moving)
            assertEquals(.75f, pose, .0001f)
        }
    }

    @Test fun terminalPublicationCanReentrantlyStartANewGesture() = library {
        gesture(.6f)
        motion.cancelBack()
        motion.movementChanged = {
            if (!motion.moving) {
                motion.movementChanged = {}
                gesture(.3f, BackEventCompat.EDGE_RIGHT)
            }
        }
        settle()
        assertTrue(motion.moving)
        assertNull(animator)
        assertEquals(.7f, pose, .0001f)
        motion.progressBack(.5f)
        assertEquals(.5f, pose, .0001f)
        assertEquals("library", routes.current)
    }

    @Test fun initialPublicationCanReplaceOrRetireTheGestureSynchronously() {
        for (retire in listOf(false, true)) library {
            motion.movementChanged = {
                if (motion.moving) {
                    motion.movementChanged = {}
                    if (retire) motion.retire() else gesture(.3f, BackEventCompat.EDGE_RIGHT)
                }
            }
            startBack()
            assertEquals(!retire, motion.moving)
            assertNull(animator)
            if (!retire) assertEquals(.7f, pose, .0001f)
            assertEquals("library", routes.current)
        }
    }

    @Test fun terminalPublicationMayRetireItsWindowWithoutLeavingFramesOrCommitting() = library {
        for (progress in listOf(0f, .6f)) {
            gesture(progress)
            var retirements = 0
            motion.movementChanged = {
                if (!motion.moving) {
                    motion.movementChanged = {}
                    retirements++
                    motion.retire()
                }
            }
            motion.cancelBack()
            settle()
            assertEquals(1, retirements)
            motion.progressBack(.9f)
            motion.cancelBack()
            assertLibraryIdle()
        }
    }

    @Test fun cancelledReplacementBeforeAnyProgressRestoresLibraryAndCanCommitFreshBack() = library {
        gesture(.6f)
        motion.cancelBack()
        startBack()
        val held = pose
        assertEquals(.4f, held, .0001f)
        motion.cancelBack()
        assertEquals(held, pose, 0f)
        settle()
        assertLibraryIdle()
        hardwareBack()
        val closing = checkNotNull(animator)
        assertEquals(listOf("home", "library"), routes.snapshot())
        hardwareBack()
        assertSame(closing, animator)
        settle()
        assertFalse(motion.moving)
        assertEquals(listOf("home"), routes.snapshot())
    }

    @Test fun acceptedCloseIgnoresCancellationAndCanRetireInsideItsTerminalPublication() = library {
        gesture(.7f)
        hardwareBack()
        val closing = checkNotNull(animator)
        motion.cancelBack()
        assertSame(closing, animator)
        assertEquals(listOf("home", "library"), routes.snapshot())
        var released = 0
        motion.movementChanged = {
            if (!motion.moving) {
                motion.movementChanged = {}
                released++
                motion.retire()
            }
        }
        settle()
        assertEquals(1, released)
        assertFalse(motion.moving)
        assertNull(animator)
        assertEquals(listOf("home"), routes.snapshot())
    }

    // Restore Library cold, so its Home destination must come from the Activity's renderer.
    @Config(application = ReverbApplication::class)
    @Test fun activityAdmitsOnlyLibraryOverHomeAndRetiresOpenStreamsOnStop() {
        val app: Application = RuntimeEnvironment.getApplication()
        val prefs = getRecorderPreferences(app)
        val previous = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val oldScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            setScale.invoke(null, 1f)
            for (parent in listOf("home", "settings")) {
                val history = if (parent == "home") arrayListOf("home", "library")
                    else arrayListOf("home", parent, "library")
                val controller = Robolectric.buildActivity(MainActivity::class.java)
                controller.create(Bundle().apply { putStringArrayList(NATIVE_ROUTES, history) }).start().resume()
                val activity = controller.get()
                try {
                    fun field(name: String): Any = MainActivity::class.java.getDeclaredField(name).run {
                        isAccessible = true
                        get(activity)
                    }
                    val routes = field("routes") as NativeRouteStack
                    val motion = field("motion") as NativeScreenMotion
                    val renderer = field("renderer") as NativeReverbWindow
                    val back = activity.onBackPressedDispatcher
                    val main = shadowOf(Looper.getMainLooper())
                    val destination = NativeScreenMotion::class.java.getDeclaredField("destination").apply { isAccessible = true }
                    fun owner() = (field("owners") as Map<*, *>)["library"] as? NativeLibraryScreen
                    fun state(stage: String): String {
                        val viewport = renderer.libraryViewport
                        val picture = destination.get(motion) as? android.graphics.Picture
                        return "$stage parent=$parent routes=${routes.snapshot()} ownerAllowsBack=${owner()?.previewsRouteBack} " +
                            "focused=${motion.hasWindowFocus()} library=${viewport?.width}x${viewport?.height} " +
                            "moving=${motion.moving} destination=${picture?.width}x${picture?.height}"
                    }
                    fun await(stage: String, ready: () -> Boolean) {
                        repeat(90) {
                            if (ready()) return
                            main.idleFor(Duration.ofMillis(16))
                        }
                        assertTrue(state(stage), ready())
                    }
                    fun mount(stage: String): View {
                        controller.visible()
                        await("$stage attached window") { motion.isAttachedToWindow }
                        controller.windowFocusChanged(true)
                        await("$stage focused Library") {
                            val viewport = activity.nativeLibraryViewport()
                            val toolbarBack = motion.content.findViewWithTag<View>("nav:back")
                            viewport != null && viewport.isAttachedToWindow && viewport.isShown && viewport.hasWindowFocus() &&
                                viewport.width > 0 && viewport.height > 0 && toolbarBack != null &&
                                toolbarBack.isAttachedToWindow && toolbarBack.rootView === viewport.rootView &&
                                toolbarBack.isShown && toolbarBack.width > 0 && toolbarBack.height > 0 &&
                                toolbarBack.getGlobalVisibleRect(android.graphics.Rect()) &&
                                owner()?.previewsRouteBack == true
                        }
                        await("$stage measured Home preview") {
                            motion.preview("home")?.let {
                                it.width > 0 && it.height > 0 && it.width == motion.content.width && it.height == motion.content.height
                            } == true
                        }
                        return requireNotNull(activity.nativeLibraryViewport())
                    }
                    fun checkAdmission(stage: String) {
                        val message = state(stage)
                        val picture = destination.get(motion) as? android.graphics.Picture
                        assertTrue(message, owner()?.previewsRouteBack == true)
                        assertEquals(message, parent == "home", motion.moving)
                        if (parent == "home") {
                            assertNotNull(message, picture)
                            assertEquals(message, motion.content.width, requireNotNull(picture).width)
                            assertEquals(message, motion.content.height, picture.height)
                        } else assertNull(message, picture)
                    }

                    val firstViewport = mount("initial")
                    assertEquals(history, routes.snapshot())
                    fun progress(value: Float) = BackEventCompat(0f, 0f, value, BackEventCompat.EDGE_RIGHT)
                    back.dispatchOnBackStarted(progress(0f))
                    back.dispatchOnBackProgressed(progress(.6f))
                    checkAdmission("after .6 progress")
                    controller.pause().stop()
                    assertFalse(motion.moving)
                    assertFalse(firstViewport.isAttachedToWindow)
                    back.dispatchOnBackCancelled()
                    assertEquals(history, routes.snapshot())
                    controller.restart().start().resume()
                    assertNotSame(firstViewport, mount("restart"))
                    back.dispatchOnBackStarted(progress(0f))
                    checkAdmission("restarted Back")
                    back.onBackPressed()
                    if (parent == "home") {
                        assertEquals(history, routes.snapshot())
                        assertTrue(motion.closingToHome)
                        val continuation = NativeScreenMotion::class.java.getDeclaredField("animator").run {
                            isAccessible = true
                            get(motion) as ValueAnimator
                        }
                        continuation.currentPlayTime = continuation.duration / 2
                        assertEquals(history, routes.snapshot())
                        continuation.end()
                    }
                    assertEquals(parent, routes.current)
                    assertEquals(history.dropLast(1), routes.snapshot())
                } finally {
                    controller.pause().stop().destroy()
                }
            }
        } finally {
            try { setScale.invoke(null, oldScale) } finally {
                assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, previous).commit())
            }
        }
    }

    @Test fun zeroScalePreservesInteractivePoseAndSnapsOnlyOnRelease() = library {
        val setter = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
        setter.isAccessible = true
        val previous = ValueAnimator.getDurationScale()
        try {
            setter.invoke(null, 0f)
            gesture(.6f)
            assertEquals(.4f, pose, .0001f)
            motion.cancelBack()
            assertLibraryIdle()
            gesture(.3f, BackEventCompat.EDGE_RIGHT)
            assertEquals(.7f, pose, .0001f)
            hardwareBack()
            assertEquals("home", routes.current)
            assertEquals(0f, pose, 0f)
            assertNull(animator)
            assertFalse(motion.moving)
        } finally { setter.invoke(null, previous) }
    }
}
