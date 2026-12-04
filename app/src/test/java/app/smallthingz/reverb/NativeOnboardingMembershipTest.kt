package app.smallthingz.reverb

import android.app.Application
import android.view.KeyEvent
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

    private fun NativeOnboardingRenderedRecoveryTest.Fixture.pager() =
        requireNotNull(content.findViewWithTag<NativeOnboardingPagerViewport>("onboarding.pager"))

    private fun NativeOnboardingRenderedRecoveryTest.Fixture.assertMembership(step: Int, placed: IntRange = step..step) {
        val ids = screen.page().items.map { it.id }
        assertEquals(listOf(markers[step]), markers.filter { it in ids })
        val pager = pager()
        val focusables = ArrayList<View>()
        pager.addFocusables(focusables, View.FOCUS_FORWARD, View.FOCUSABLES_ALL)
        assertEquals(labels.size, pager.childCount)
        for (index in labels.indices) {
            val body = pager.getChildAt(index) as ScrollView
            assertEquals("onboarding.page.$index", body.tag)
            val marker = control(labels[index])
            assertTrue(generateSequence(marker.parent) { it.parent }.any { it === body })
            val expected = if (index in placed) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            assertEquals("Exposure for retained page $index", expected, body.importantForAccessibility)
            if (index !in placed) assertFalse(focusables.any { view ->
                view === body || generateSequence(view.parent) { it.parent }.any { it === body }
            })
        }
        assertEquals(step != 0, "back" in ids)
        assertEquals(step < 2, "next" in ids)
        assertEquals(step == 2, "finish" in ids)
    }

    private suspend fun NativeOnboardingRenderedRecoveryTest.Fixture.crossPageFocus(from: Int, to: Int) {
        val pager = pager()
        val forward = to > from
        fun candidates(page: Int) = (pager.getChildAt(page) as ScrollView).getFocusables(View.FOCUS_FORWARD)
            .filter { it.isClickable && it.isEnabled }
        activity.window.decorView.requestFocusFromTouch()
        val source = if (forward) candidates(from).last() else candidates(from).first()
        val expected = if (forward) candidates(to).first() else candidates(to).last()
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, pager.getChildAt(to).importantForAccessibility)
        assertTrue(source.requestFocus())
        val key = if (forward) KeyEvent.KEYCODE_NAVIGATE_NEXT else KeyEvent.KEYCODE_NAVIGATE_PREVIOUS
        assertTrue(pager.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
        assertSame("Cross-page search must grant focus to the actual offscreen target", expected, activity.currentFocus)
        pager.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        await("Retained focus follows the reveal to step $to") {
            assertTrue(expected.isAttachedToWindow)
            assertSame(expected, activity.currentFocus)
            val state = screen.page().onboardingPager
            state?.visible == true && !state.moving && state.settledPage == to &&
                pager.getChildAt(to).importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        assertMembership(to)
    }

    private data class Pins(val placed: IntRange, val required: Set<Int>, val bodies: List<View>)

    private fun NativeOnboardingRenderedRecoveryTest.Fixture.retainedPins(): List<Pins> {
        val pager = pager()
        val bodyByPage = labels.mapIndexed { index, label ->
            val marker = control(label)
            val body = generateSequence(marker.parent) { it.parent }.filterIsInstance<ScrollView>().first()
            assertSame(pager.getChildAt(index), body)
            assertTrue(body.isAttachedToWindow)
            body
        }
        return buildList {
            for (first in 0..2) for (last in first..2) for (bits in 0..7) for (focused in listOf(null, 0, 1, 2)) {
                val placed = first..last
                val search = labels.indices.filter { bits and (1 shl it) != 0 }
                // Independent released membership oracle. All potentially pinned bodies now stay mounted.
                val required = (placed.toSet() + search + listOfNotNull(focused)).toSortedSet()
                add(Pins(placed, required, required.map(bodyByPage::get)))
            }
        }
    }

    @Test fun allPagePinsAndMembershipTransitionsMatchPriorOrderedSets() = mounted {
        val before = retainedPins()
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
        move(last, 1)
        crossPageFocus(1, 2)
        crossPageFocus(2, 1)
        val after = retainedPins()
        assertEquals(192, before.size)
        assertEquals(192, after.size)
        for (previous in before) for (next in after) {
            val sameMembership = previous.required == next.required && previous.placed == next.placed
            assertEquals(sameMembership, previous.bodies == next.bodies && previous.placed == next.placed)
        }
    }

    @Test fun actualViewportPlacementBoundariesRetainSearchAndFocusedPins() = mounted {
        for (step in 0..2) {
            if (step != 0) move(step - 1, step)
            for (size in listOf(0, 1, 17, 480, 1080)) {
                val pager = pager()
                val height = pager.height
                fun place(page: Int, fraction: Float = 0f) {
                    pager.requestScrollToPage(page, fraction)
                    // Constrain the viewport alone. A zero-width Activity retires the entire renderer.
                    pager.measure(View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    pager.layout(pager.left, pager.top, pager.left + size, pager.top + height)
                    assertTrue(pager.isAttachedToWindow)
                }
                place(step)
                if (size == 0) {
                    assertEquals(2, pager.currentPage)
                    assertMembership(step, 2..2)
                    continue
                }
                val maximum = size * 2
                val offsets = listOf(0, size - 1, size, size + 1, maximum).map { it.coerceIn(0, maximum) }.distinct()
                for (offset in offsets) {
                    val first = offset / size
                    val remainder = offset % size
                    val current = if (remainder * 2 > size) first + 1 else first
                    val last = if (remainder == 0) first else first + 1
                    place(current, (offset - current * size).toFloat() / size)
                    assertEquals(current, pager.currentPage)
                    control(labels[current]).focusSearch(View.FOCUS_FORWARD)
                    assertMembership(current, first..last)
                }
                place(step)
                val viewport = pager.getChildAt(step) as ScrollView
                for (offset in offsets) {
                    viewport.scrollTo(0, offset)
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
