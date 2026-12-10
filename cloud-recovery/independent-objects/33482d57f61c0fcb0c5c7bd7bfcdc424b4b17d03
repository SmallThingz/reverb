package app.smallthingz.reverb

import android.graphics.Color
import android.view.MotionEvent
import android.app.Application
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
class PredictiveBackMotionTest {
    private fun panel(width: Int = 1080, run: NativePanelFrames.() -> Unit) {
        NativePanelFrames("library", width).use { it.run() }
    }

    @Test fun backBeforeFirstLibraryFrame_cancelsFromHome() = panel {
        open()
        begin()
        checkPose(0f)
        cancel()
        seek(.25f)
        settle()
        checkPose(1f)
    }

    @Test fun partialOpening_predictiveReversalThenCancel() = panel {
        open()
        seek(.3f)
        begin()
        checkPose(.3f)
        progress(.5f)
        checkPose(.15f)
        progress(0f)
        checkPose(.3f)
        cancel()
        seek(.8f)
        settle()
        checkPose(1f)
    }

    @Test fun partialAcceptedClose_reopenAndPreviewKeepPose() = panel {
        open()
        seek(.4f)
        back()
        checkPose(.4f)
        seek(.2f)
        open()
        checkPose(.2f)
        seek(.3f)
        begin()
        checkPose(.3f)
        progress(.5f)
        checkPose(.15f)
        progress(1f)
        checkPose(0f)
    }

    @Test fun previewCleanup_keepsIntermediateFrame() = panel {
        open()
        seek(.4f)
        begin()
        progress(.5f)
        checkPose(.2f)
        cancel()
        checkPose(.2f)
        seek(.3f)
        settle()
        checkPose(1f)
    }

    @Test fun ordinaryClose_retiresAtHome() = panel {
        open()
        settle()
        back()
        checkPose(1f)
        seek(.75f)
        seek(.25f)
        settle()
        checkPose(0f)
        open()
        seek(.25f)
    }

    @Test fun interruptedClose_reopensFromHeldFrame() = panel {
        open()
        settle()
        back()
        seek(.4f)
        open()
        checkPose(.4f)
        seek(.8f)
        settle()
        checkPose(1f)
        begin()
        progress(.3f)
        checkPose(.7f)
    }

    @Test fun cancelledOpening_remainsAtHomeBeforeAcceptedOpen() = panel {
        val slop = android.view.ViewConfiguration.get(host.activity).scaledTouchSlop
        val height = host.motion.height
        host.motion.preview = { android.graphics.Picture().apply {
            beginRecording(host.motion.width, height).drawColor(Color.RED)
            endRecording()
        } }
        host.touch.one(MotionEvent.ACTION_DOWN, 20f, 900f)
        for (p in listOf(.2f, .6f, .3f)) {
            host.touch.one(MotionEvent.ACTION_MOVE, 20f, 900f - slop - p * height)
            checkPose(p)
        }
        host.touch.one(MotionEvent.ACTION_CANCEL, 20f, 500f)
        settle()
        checkPose(0f)
        open()
        seek(.4f)
        settle()
        checkPose(1f)
    }

    @Test fun predictiveReversal_cancelsAtOpenAndCommitsAtHome() = panel {
        open()
        settle()
        begin()
        for (p in listOf(.3f, .8f, 1f)) { progress(1f - p); checkPose(p) }
        cancel()
        checkPose(1f)
        back()
        settle()
        checkPose(0f)
    }

    @Test fun libraryRollbackUses160msFromEachDisplacedPose() = panel {
        open()
        settle()
        for (raw in listOf(.1f, .4f, .9f, 1f)) {
            begin()
            progress(raw)
            cancel()
            checkPose(1f - raw)
            val rollback = checkNotNull(host.animator)
            assertEquals(160L, rollback.duration)
            rollback.currentPlayTime = 80L
            // FastOutSlowIn has traversed about 77.56% of the distance at half time.
            assertEquals(1f - raw + raw * .7756f, host.pose, .002f)
            val held = host.pose
            checkPose(held)
            host.motion.cancelBack()
            assertSame(rollback, host.animator)
            assertEquals(held, host.pose, 0f)
            settle()
            assertEquals("library", host.routes.current)
            stopped()
            checkPose(1f)
        }
        begin()
        cancel()
        stopped()
        checkPose(1f)
    }

    @Test fun repeatedOrdinaryBackDuringPartialOpeningKeepsItsTerminalOwner() = panel {
        open()
        seek(.6f)
        host.hardwareBack()
        checkPose(.6f)
        val closing = checkNotNull(host.animator)
        assertEquals(132L, closing.duration)
        closing.currentPlayTime = 66L
        val held = host.pose
        assertEquals(.135f, held, .002f)
        host.hardwareBack()
        assertSame(closing, host.animator)
        checkPose(held)
        assertEquals(listOf("home", "library"), host.routes.snapshot())
        closing.currentPlayTime = 80L
        assertEquals(.072f, host.pose, .002f)
        settle()
        assertEquals(0f, host.pose, 0f)
        assertEquals(listOf("home"), host.routes.snapshot())
        stopped()
    }

    @Test fun committedRelease_guardsRouteUntilTerminal() = panel {
        open()
        settle()
        begin()
        progress(.4f)
        commitBack()
        checkPose(.6f)
        assertEquals(132L, host.animator!!.duration)
        assertEquals(listOf("home", "library"), host.routes.snapshot())
        assertTrue(host.motion.closingToHome)
        seek(.3f)
        assertEquals("library", host.routes.current)
        val closing = host.animator
        host.hardwareBack()
        assertSame(closing, host.animator)
        checkPose(.3f)
        assertEquals("library", host.routes.current)
        settle()
        assertEquals(listOf("home"), host.routes.snapshot())
        assertFalse(host.motion.closingToHome)
        checkPose(0f)
    }

    @Test fun continuationDuration_scalesAndClamps() = panel {
        for ((raw, duration) in listOf(-1f to 220L, 0f to 220L, .5f to 110L, .9f to 22L, 1f to 0L, 2f to 0L)) {
            open()
            settle()
            begin()
            progress(raw)
            commitBack()
            assertEquals(duration, host.animator?.duration ?: 0L)
            settle()
            checkPose(0f)
        }
    }

    @Test fun forwardMotion_clearsCompletedDismissal() = panel {
        open()
        settle()
        back()
        settle()
        open()
        assertFalse(host.motion.closingToHome)
        settle()
        checkPose(1f)
    }

    @Test fun committedDismissal_neverFallsBackToOpen() = panel {
        open()
        settle()
        begin()
        progress(.3f)
        checkPose(.7f)
        commitBack()
        seek(.65f)
        settle()
        checkPose(0f)
    }

    @Test fun completedDismissal_admitsVisibleReopen() = panel {
        open()
        settle()
        begin()
        progress(1f)
        commitBack()
        open()
        seek(.4f)
    }
}
