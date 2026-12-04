package app.smallthingz.reverb

import android.app.Application
import android.view.View
import android.widget.TextView
import android.widget.ScrollView
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, SettingsPublicationEnvironmentShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeOnboardingMembershipTest {
    private val markers = listOf("permission.MICROPHONE", "buffer.one", "compression")
    private val labels = listOf(R.string.onboarding_microphone_title,
        R.string.onboarding_one_shot_title, R.string.output_compression)

    private fun mounted(test: suspend NativeOnboardingRenderedRecoveryTest.Fixture.() -> Unit) = runBlocking {
        val fixture = NativeOnboardingRenderedRecoveryTest.Fixture()
        try {
            fixture.initialize()
            fixture.start()
            fixture.awaitPage(0)
            fixture.test()
        } finally {
            fixture.close()
        }
    }

    private suspend fun NativeOnboardingRenderedRecoveryTest.Fixture.move(from: Int, to: Int) {
        var step = from
        while (step != to) {
            val forward = step < to
            click(if (forward) R.string.onboarding_continue else R.string.onboarding_back)
            step += if (forward) 1 else -1
            awaitPage(step)
        }
    }

    private fun NativeOnboardingRenderedRecoveryTest.Fixture.assertMembership(step: Int) {
        val ids = screen.page().items.map { it.id }
        assertEquals(listOf(markers[step]), markers.filter { it in ids })
        for (index in labels.indices) {
            assertEquals(if (index == step) 1 else 0, controls(labels[index]).size)
        }
        assertEquals(step != 0, "back" in ids)
        assertEquals(step < 2, "next" in ids)
        assertEquals(step == 2, "finish" in ids)
    }

    @Test fun allPagePinsAndMembershipTransitionsMatchPriorOrderedSets() = mounted {
        var last = 0
        for (from in 0..2) for (to in 0..2) {
            move(last, from)
            assertMembership(from)
            val source = control(if (from == 2) R.string.onboarding_get_started else R.string.onboarding_continue)
            activity.window.decorView.requestFocusFromTouch()
            assertTrue(source.requestFocus())
            for (direction in listOf(View.FOCUS_FORWARD, View.FOCUS_BACKWARD, View.FOCUS_UP, View.FOCUS_DOWN)) {
                source.focusSearch(direction)?.let { candidate ->
                    assertTrue(candidate.isAttachedToWindow && candidate.isShown)
                    val targetLabel = (candidate as? TextView)?.text?.toString()?.substringBefore('\n')
                    assertFalse(labels.indices.filter { it != from }.any { activity.getString(labels[it]) == targetLabel })
                }
                assertSame(source, activity.currentFocus)
                assertMembership(from)
            }
            move(from, to)
            assertMembership(to)
            last = to
        }
    }

    @Test fun actualViewportPlacementBoundariesRetainSearchAndFocusedPins() = mounted {
        for (step in 0..2) {
            if (step != 0) move(step - 1, step)
            for (size in listOf(0, 1, 17, 480, 1080)) {
                width = size
                frame()
                val viewport = requireNotNull(control(labels[step]).let { control ->
                    generateSequence(control.parent) { it.parent }.filterIsInstance<ScrollView>().firstOrNull()
                })
                val maximum = size * 2
                val offsets = listOf(0, size - 1, size, size + 1, maximum).map { it.coerceIn(0, maximum) }.distinct()
                for (offset in offsets) {
                    viewport.scrollTo(0, offset)
                    control(labels[step]).focusSearch(View.FOCUS_FORWARD)
                    assertMembership(step)
                    val saved = screen.saveState()
                    assertEquals(step, saved.getInt("step", -1))
                    val offsetsByStep = requireNotNull(saved.getBundle("native_onboarding_viewport")?.getIntArray("vertical"))
                    assertEquals(viewport.scrollY, offsetsByStep[step])
                }
            }
            width = 199
            frame()
        }
    }
}
