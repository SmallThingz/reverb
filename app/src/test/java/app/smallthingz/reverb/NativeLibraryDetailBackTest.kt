package app.smallthingz.reverb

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

    private class Scene {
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
        }, { assertSame(token, it); terminal.add("commit") }, { assertSame(token, it); terminal.add("cancel") })
        val clock: ValueAnimator get() = NativeLibraryDetailBack::class.java.getDeclaredField("animator")
            .apply { isAccessible = true }.get(control) as ValueAnimator
    }

    @Test fun commitUsesRemainingDistanceSwallowsDuplicateAndRetiresAfterAction() = with(Scene()) {
        assertFalse(control.pressed())
        assertTrue(control.start(event(.1f)))
        assertEquals(0f, pose, 0f)
        control.progress(event(.4f))
        assertEquals(.4f, pose, 0f)
        assertEquals(BackEventCompat.EDGE_RIGHT, edge)
        assertTrue(control.pressed(tracked = true))
        val commit = clock
        assertEquals(132L, commit.duration)
        assertTrue(control.pressed())
        assertSame(commit, clock)
        assertTrue(terminal.isEmpty())
        commit.end()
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
}
