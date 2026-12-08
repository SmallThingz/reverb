package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerViewport
import android.app.Application
import android.graphics.Rect
import android.view.KeyEvent
import android.view.View
import android.widget.ScrollView
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-w199dp-h421dp-mdpi", application = Application::class,
    shadows = [JournalHostIoShadow::class, SettingsPublicationEnvironmentShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeOnboardingMembershipTest {
    @get:Rule val frames: TestRule = OnboardingRecoveryFrameClock()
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

    private fun NativeOnboardingRenderedRecoveryTest.Fixture.assertFocused(page: Int, leaf: View, case: String) {
        val pager = pager()
        val body = pager.getChildAt(page)
        val decor = activity.window.decorView
        val context = "$case leaf=$leaf attached=${leaf.isAttachedToWindow} root=${leaf.rootView} " +
            "bodyFocus=${body.findFocus()} pagerFocus=${pager.findFocus()} decorFocus=${decor.findFocus()} " +
            "windowFocus=${activity.window.currentFocus}"
        assertTrue(context, leaf.isAttachedToWindow && leaf.isFocused)
        assertSame(context, decor, leaf.rootView)
        assertSame(context, leaf, body.findFocus())
        assertSame(context, leaf, pager.findFocus())
        assertSame(context, leaf, decor.findFocus())
        // ShadowActivity.getCurrentFocus() reads an unrelated shadow field in Robolectric 4.15.1.
        assertSame(context, leaf, activity.window.currentFocus)
    }

    private suspend fun NativeOnboardingRenderedRecoveryTest.Fixture.focusSource(
        page: Int, case: String, resolve: (ScrollView, NativePage) -> View?,
    ): View {
        var source: View? = null
        var observed = "none"
        try {
            await("$case measured enabled nested source") {
                val model = publishedPager ?: return@await false
                val body = pager().getChildAt(page) as ScrollView
                val rows = model.pages[page]
                val leaf = resolve(body, rows)
                observed = "settled=${model.settledPage} target=${model.targetPage} moving=${model.moving} " +
                    "visible=${model.visible} body=${body.width}x${body.height} y=${body.scrollY} " +
                    "published=${rows.items.map { it.id to it.enabled }} leaf=$leaf attached=${leaf?.isAttachedToWindow} " +
                    "windowFocus=${leaf?.hasWindowFocus()} shown=${leaf?.isShown} enabled=${leaf?.isEnabled} " +
                    "focusable=${leaf?.isFocusable} laidOut=${leaf?.isLaidOut} requested=${leaf?.isLayoutRequested} " +
                    "measured=${leaf?.measuredWidth}x${leaf?.measuredHeight} size=${leaf?.width}x${leaf?.height}"
                source = leaf
                model.visible && !model.moving && model.targetPage == null && model.settledPage == page &&
                    leaf != null && leaf.isAttachedToWindow && leaf.hasWindowFocus() && leaf.isShown &&
                    leaf.isEnabled && leaf.isFocusable && leaf.isLaidOut && !leaf.isLayoutRequested &&
                    leaf.width > 0 && leaf.height > 0
            }
        } catch (failure: AssertionError) {
            throw AssertionError("$case $observed", failure)
        }
        val leaf = requireNotNull(source)
        val body = pager().getChildAt(page)
        assertTrue("$case source must belong to page $page", generateSequence(leaf.parent) { it.parent }.any { it === body })
        leaf.requestRectangleOnScreen(Rect(0, 0, leaf.width, leaf.height), true)
        assertTrue("$case requestFocusFromTouch", leaf.requestFocusFromTouch())
        assertFocused(page, leaf, "$case before search")
        return leaf
    }

    private fun NativeOnboardingRenderedRecoveryTest.Fixture.assertMembership(step: Int, placed: IntRange = step..step) {
        val items = screen.page().items
        val ids = items.map { it.id }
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
        val back = items.single { it.id == "back" }
        if (step == 0) assertFalse(back.enabled)
        assertEquals(step < 2, "next" in ids)
        assertEquals(step == 2, "finish" in ids)
    }

    private suspend fun NativeOnboardingRenderedRecoveryTest.Fixture.crossPageFocus(from: Int, to: Int) {
        val pager = pager()
        val forward = to > from
        fun candidates(page: Int) = (pager.getChildAt(page) as ScrollView).getFocusables(View.FOCUS_FORWARD)
            .filter { it.isClickable && it.isEnabled }
        val case = "from=$from to=$to direction=${if (forward) "NAVIGATE_NEXT" else "NAVIGATE_PREVIOUS"}"
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, pager.getChildAt(to).importantForAccessibility)
        focusSource(from, case) { _, _ -> if (forward) candidates(from).lastOrNull() else candidates(from).firstOrNull() }
        val expected = if (forward) candidates(to).first() else candidates(to).last()
        val key = if (forward) KeyEvent.KEYCODE_NAVIGATE_NEXT else KeyEvent.KEYCODE_NAVIGATE_PREVIOUS
        assertTrue(case, pager.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
        assertFocused(to, expected, "$case offscreen target after DOWN")
        pager.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        await("Retained focus follows the reveal to step $to") {
            assertTrue(expected.isAttachedToWindow)
            assertFocused(to, expected, "$case retained through reveal")
            val state = screen.page().onboardingPager
            state?.visible == true && !state.moving && state.settledPage == to &&
                pager.getChildAt(to).importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        assertMembership(to)
    }

    private data class Pins(val placed: IntRange, val required: Set<Int>, val bodies: List<View>)

    private fun NativeOnboardingRenderedRecoveryTest.Fixture.retainedPins(): List<Pins> {
        val pager = pager()
        val bodyByPage: List<View> = labels.mapIndexed { index, label ->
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
                val retained = (0 until pager.childCount).map(pager::getChildAt).filter { body ->
                    val index = bodyByPage.indexOf(body)
                    index in placed || index in search || index == focused
                }
                assertEquals("placed=$placed search=$bits focused=$focused", required.toList(), retained.map(bodyByPage::indexOf))
                add(Pins(placed, required, retained))
            }
        }
    }

    @Test fun allPagePinsAndMembershipTransitionsMatchPriorOrderedSets() = mounted {
        val before = retainedPins()
        var last = 0
        for (from in 0..2) for (to in 0..2) {
            move(last, from)
            assertMembership(from)
            val id = listOf("permission.ALL_FILES", "buffer.one", "silence")[from]
            val label = listOf(R.string.settings_all_files_optional, R.string.onboarding_one_shot_title, R.string.silence_title)[from]
            val source = focusSource(from, "from=$from to=$to direction=FORWARD id=$id") { body, rows ->
                val item = rows.items.singleOrNull { it.id == id && it.enabled } ?: return@focusSource null
                assertEquals(activity.getString(label), item.label)
                controls(label).singleOrNull { view ->
                    generateSequence(view.parent) { it.parent }.any { it === body }
                }
            }
            for ((name, direction) in listOf("FORWARD" to View.FOCUS_FORWARD, "BACKWARD" to View.FOCUS_BACKWARD,
                "UP" to View.FOCUS_UP, "DOWN" to View.FOCUS_DOWN)) {
                val case = "from=$from to=$to direction=$name"
                assertFocused(from, source, "$case before focusSearch")
                source.focusSearch(direction)?.let { candidate ->
                    assertTrue("$case attached and shown candidate $candidate", candidate.isAttachedToWindow && candidate.isShown)
                    for (other in labels.indices.filter { it != from }) {
                        val offscreen = pager().getChildAt(other)
                        assertFalse("$case candidate belongs to offscreen page $other",
                            candidate === offscreen || generateSequence(candidate.parent) { it.parent }.any { it === offscreen })
                    }
                }
                assertFocused(from, source, "$case after focusSearch")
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
            val originalWidth = pager().width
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
            // The last isolated probe assigned the child a 1080px MeasureSpec. Return it to the
            // real host layout before using a fixed-footer action in the next iteration.
            val pager = pager()
            pager.requestLayout()
            await("step=$step parent restored pager width=$originalWidth after isolated placement") {
                pager.isAttachedToWindow && pager.width == originalWidth && pager.measuredWidth == originalWidth &&
                    originalWidth > 0 && !pager.isLayoutRequested
            }
        }
    }
}
