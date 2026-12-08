package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryDetailBack
import android.animation.ValueAnimator
import android.app.Application
import androidx.activity.BackEventCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryDetailBackTest {
    private fun event(raw: Float, edge: Int = BackEventCompat.EDGE_RIGHT) = BackEventCompat(0f, 0f, raw, edge)

    private class Scene(animateHardwareBack: Boolean = false) {
        val token = Any()
        var candidate: Any? = token
        var pose = -1f
        var edge = -1
        val terminal = mutableListOf<String>()
        val control = NativeLibraryDetailBack({ candidate }, { owner, active, value, physicalEdge ->
            assertSame(token, owner)
            pose = value
            edge = physicalEdge
            if (!active) terminal.add("inactive")
        }, { assertSame(token, it); terminal.add("commit") }, { assertSame(token, it); terminal.add("cancel") },
            admitsHardwareBack = { animateHardwareBack })
        val clock: ValueAnimator get() = NativeLibraryDetailBack::class.java.getDeclaredField("animator")
            .apply { isAccessible = true }.get(control) as ValueAnimator
    }

    @Test fun commitUsesRemainingDistanceSwallowsDuplicateAndRetiresAfterAction() = with(Scene()) {
        assertFalse(control.pressed())
        assertFalse(control.handlingBack)
        assertTrue(control.start(event(.1f)))
        assertTrue(control.handlingBack)
        assertEquals(0f, pose, 0f)
        control.progress(event(.4f))
        assertEquals(.4f, pose, 0f)
        assertEquals(BackEventCompat.EDGE_RIGHT, edge)
        assertTrue(control.pressed(tracked = true))
        val commit = clock
        assertEquals(132L, commit.duration)
        assertTrue(control.pressed())
        assertTrue(control.handlingBack)
        assertSame(commit, clock)
        assertTrue(terminal.isEmpty())
        commit.end()
        assertFalse(control.handlingBack)
        assertEquals(listOf("commit", "inactive"), terminal)
        assertTrue(control.pressed(tracked = true))
        assertFalse(control.pressed())
        assertEquals(2, terminal.size)
    }

    @Test fun rollbackRetakeMapsBothSidesOfNewEventAnchorThenCancelsExactlyOnce() = with(Scene()) {
        control.start(event(0f))
        control.progress(event(.8f))
        control.cancel()
        assertEquals(160L, clock.duration)
        assertTrue(control.handlingBack)
        clock.setCurrentFraction(.3f)
        val held = pose
        assertTrue(held > 0f && held < .8f)
        assertTrue(control.start(event(.25f, BackEventCompat.EDGE_LEFT)))
        assertEquals(held, pose, 0f)
        assertEquals(BackEventCompat.EDGE_LEFT, edge)
        control.progress(event(.125f))
        assertEquals(held / 2f, pose, .00001f)
        control.progress(event(.625f))
        assertEquals(held + (1f - held) / 2f, pose, .00001f)
        control.cancel()
        val rollback = clock
        control.cancel()
        assertSame(rollback, clock)
        rollback.end()
        assertFalse(control.handlingBack)
        control.clear()
        assertEquals(listOf("cancel", "inactive"), terminal)
    }

    @Test fun replacementAndFocusLossRevokeInFlightCommitWithoutActingOnNewDetail() {
        for (replacement in listOf(true, false)) with(Scene()) {
            control.start(event(0f))
            control.progress(event(.4f))
            control.pressed(tracked = true)
            val old = clock
            if (replacement) {
                candidate = Any()
                control.refresh()
            } else control.clear()
            assertFalse(old.isRunning)
            assertTrue(control.pressed(tracked = true))
            assertEquals(listOf("cancel", "inactive"), terminal)
        }
    }

    @Test fun initialEventWithoutDeliveredProgressCommitsFromZero() = with(Scene()) {
        assertTrue(control.start(event(.4f)))
        assertEquals(0f, pose, 0f)
        assertTrue(control.pressed(tracked = true))
        assertEquals(220L, clock.duration)
        clock.end()
        assertEquals(listOf("commit", "inactive"), terminal)
    }

    @Test fun lastFractionRetainsItsReservationUntilTheFinalMillisecond() = with(Scene()) {
        assertTrue(control.start(event(0f)))
        control.progress(event(.999f))
        assertTrue(control.pressed(tracked = true))
        assertTrue(control.handlingBack)
        assertTrue(terminal.isEmpty())
        assertEquals(1L, clock.duration)
        clock.end()
        assertFalse(control.handlingBack)
        assertEquals(listOf("commit", "inactive"), terminal)
    }

    @Test fun selectionHardwareBackStartsFromZeroAndClearsOnlyAtTheTerminalFrame() =
        with(Scene(animateHardwareBack = true)) {
            assertTrue(control.pressed())
            val closing = clock
            assertEquals(220L, closing.duration)
            assertEquals(0f, pose, 0f)
            assertEquals(BackEventCompat.EDGE_NONE, edge)
            assertTrue(control.pressed())
            assertSame(closing, clock)
            assertTrue(terminal.isEmpty())
            closing.end()
            assertEquals(listOf("commit", "inactive"), terminal)
            candidate = null
            assertFalse(control.pressed())
        }

    @Test fun selectionHardwareBackDuringRollbackUsesTheHeldPoseAndEdge() =
        with(Scene(animateHardwareBack = true)) {
            control.start(event(0f))
            control.progress(event(.8f))
            control.cancel()
            val rollback = clock
            rollback.setCurrentFraction(.25f)
            val held = pose
            assertTrue(held > 0f && held < .8f)
            assertTrue(control.pressed())
            assertFalse(rollback.isRunning)
            assertEquals(held, pose, .00001f)
            assertEquals(BackEventCompat.EDGE_RIGHT, edge)
            assertEquals(Math.round(220 * (1f - held)).toLong(), clock.duration)
            assertTrue(terminal.isEmpty())
            clock.end()
            assertEquals(listOf("commit", "inactive"), terminal)
        }

    @Test fun hiddenSelectionRetiresRollbackAndCannotActOnTheNextSession() =
        with(Scene(animateHardwareBack = true)) {
            candidate = null
            assertFalse(control.start(event(.6f)))
            assertFalse(control.pressed())
            assertTrue(terminal.isEmpty())
            candidate = token
            control.start(event(.6f))
            control.progress(event(.25f))
            control.cancel()
            val rollback = clock
            candidate = null
            control.refresh()
            assertFalse(rollback.isRunning)
            candidate = Any()
            assertTrue(control.pressed(tracked = true))
            assertEquals(listOf("cancel", "inactive"), terminal)
        }

    @Test fun selectionRetakesRollbackAtTheNewRawAnchorThenCommitsFromDeliveredProgress() =
        with(Scene(animateHardwareBack = true)) {
            control.start(event(.4f))
            assertEquals(0f, pose, 0f)
            control.progress(event(.6f))
            control.cancel()
            clock.setCurrentFraction(.3f)
            val held = pose
            control.start(event(.25f, BackEventCompat.EDGE_LEFT))
            control.progress(event(.25f, BackEventCompat.EDGE_LEFT))
            assertEquals(held, pose, 0f)
            control.progress(event(.625f, BackEventCompat.EDGE_LEFT))
            val delivered = held + (1f - held) * .5f
            assertEquals(delivered, pose, .00001f)
            assertEquals(BackEventCompat.EDGE_LEFT, edge)
            control.pressed(tracked = true)
            assertEquals(Math.round(220 * (1f - delivered)).toLong(), clock.duration)
            assertTrue(terminal.isEmpty())
            clock.end()
            assertEquals(listOf("commit", "inactive"), terminal)
        }

    @Test fun zeroScaleSelectionCancelsWithoutClearingAndInvokesSynchronously() {
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val previous = ValueAnimator.getDurationScale()
        try {
            setScale.invoke(null, 0f)
            with(Scene(animateHardwareBack = true)) {
                control.start(event(.4f))
                assertEquals(0f, pose, 0f)
                control.progress(event(.6f))
                assertEquals(.6f, pose, 0f)
                control.cancel()
                assertEquals(listOf("cancel", "inactive"), terminal)
                control.start(event(.4f))
                control.progress(event(.25f))
                assertTrue(control.pressed(tracked = true))
                assertEquals(listOf("cancel", "inactive", "commit", "inactive"), terminal)
                candidate = null
                assertFalse(control.pressed())
            }
        } finally { setScale.invoke(null, previous) }
    }
}
