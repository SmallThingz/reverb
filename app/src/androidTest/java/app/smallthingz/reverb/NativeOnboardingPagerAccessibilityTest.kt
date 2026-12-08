package app.smallthingz.reverb

import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ScrollView
import android.view.ViewGroup
import kotlin.math.roundToInt
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeOnboardingPagerAccessibilityTest {
    private val forward = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
    private val backward = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
    private val left = android.R.id.accessibilityActionScrollLeft
    private val right = android.R.id.accessibilityActionScrollRight
    private val pageLeft = android.R.id.accessibilityActionPageLeft
    private val pageRight = android.R.id.accessibilityActionPageRight

    private fun OnboardingPagerDeviceFixture.checkActions(at: Int, rtl: Boolean) {
        runOnDeviceMain {
            assertEquals(at, step)
            val node = requireNotNull(pager.createAccessibilityNodeInfo())
            assertTrue(node.isVisibleToUser)
            assertEquals(1, node.collectionInfo?.rowCount)
            assertEquals(3, node.collectionInfo?.columnCount)
            assertTrue(node.isScrollable)
            val actual = node.actionList.map { it.id }.toSet()
            assertTrue("Screen reader can focus the collection", (if (node.isAccessibilityFocused)
                AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS else AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) in actual)
            val next = if (rtl) left else right
            val previous = if (rtl) right else left
            for (id in listOf(forward, next)) assertEquals("step=$at action=$id", at < 2, id in actual)
            for (id in listOf(backward, previous)) assertEquals("step=$at action=$id", at > 0, id in actual)
            assertEquals(Build.VERSION.SDK_INT >= 29, pageLeft in actual)
            assertEquals(Build.VERSION.SDK_INT >= 29, pageRight in actual)
        }
    }

    private fun OnboardingPagerDeviceFixture.move(action: Int, destination: Int) {
        runOnDeviceMain { assertTrue("pager rejected $action on step $step", pager.performAccessibilityAction(action, null)) }
        await("pager action $action reaches step $destination") { step == destination }
    }

    private fun OnboardingPagerDeviceFixture.reject(vararg ids: Int) {
        runOnDeviceMain {
            val before = step
            for (id in ids) assertFalse("edge accepted $id", pager.performAccessibilityAction(id, null))
            assertEquals(before, step)
        }
    }

    private fun checkNavigation(rtl: Boolean) {
        withOnboardingPager(0, 360, 640, rtl) {
            val next = if (rtl) left else right
            val previous = if (rtl) right else left
            checkActions(0, rtl)
            reject(backward, previous)
            if (Build.VERSION.SDK_INT >= 29) reject(pageLeft)
            move(forward, 1)
            checkActions(1, rtl)
            // Both neighbors exist here, so an API 28 rejection cannot be an edge refusal.
            if (Build.VERSION.SDK_INT < 29) reject(pageLeft, pageRight)
            reject(android.R.id.accessibilityActionShowOnScreen, AccessibilityNodeInfo.ACTION_SELECT)
            move(next, 2)
            checkActions(2, rtl)
            reject(forward, next)
            if (Build.VERSION.SDK_INT >= 29) reject(pageRight)
            move(backward, 1)
            move(previous, 0)
            if (Build.VERSION.SDK_INT >= 29) {
                move(pageRight, 1)
                move(pageRight, 2)
                move(pageLeft, 1)
                move(pageLeft, 0)
            }
        }
    }

    @Test fun ltrPagerAdvertisesAndPerformsOnlyAdmittedDirections() = checkNavigation(false)

    @Test fun rtlReversesPhysicalScrollButPreservesLogicalScrollAndPageActions() = checkNavigation(true)

    @Test fun partiallyScrolledFirstPageAdvertisesBackwardAccessBeforeNearestPageChanges() {
        checkFractionalEdge(0, .25f, backward)
        checkFractionalEdge(2, -.25f, forward)
    }

    private fun checkFractionalEdge(page: Int, fraction: Float, action: Int) =
        withOnboardingPager(page, 320, 420, false, offset = fraction) {
            val frames = java.util.concurrent.CountDownLatch(1)
            runOnDeviceMain {
                assertEquals(page, pager.currentPage)
                assertEquals(fraction, pager.currentPageOffsetFraction, 1f / pager.width)
                val node = pager.createAccessibilityNodeInfo()
                try {
                    val actual = node.actionList.map { it.id }.toSet()
                    assertTrue(actual.containsAll(listOf(forward, backward, left, right)))
                    assertFalse(node.isFocusable)
                    assertFalse(node.isClickable)
                    assertNull(node.contentDescription)
                    assertNull(node.text)
                    assertFalse(android.R.id.accessibilityActionScrollToPosition in actual)
                    assertFalse(android.R.id.accessibilityActionShowOnScreen in actual)
                } finally { node.recycle() }
                // Pixel bounds admit the action, but the nearest page has no neighbor in this direction.
                assertTrue(pager.performAccessibilityAction(action, null))
                pager.postOnAnimation { pager.postOnAnimation { frames.countDown() } }
            }
            assertTrue(frames.await(5, java.util.concurrent.TimeUnit.SECONDS))
            runOnDeviceMain {
                assertEquals(fraction, pager.currentPageOffsetFraction, 1f / pager.width)
                assertFalse(requireNotNull(lastPosition).moving)
            }
        }

    @Test fun backwardActionUsesNearestPageForItsDestinationDuringFractionalRestore() =
        withOnboardingPager(1, 320, 420, false, offset = .25f) {
            runOnDeviceMain {
                assertEquals(1, pager.currentPage)
                assertEquals(.25f, pager.currentPageOffsetFraction, 1f / pager.width)
            }
            move(backward, 0)
        }

    private fun View.frameOnScreen(): Rect {
        val origin = IntArray(2)
        getLocationOnScreen(origin)
        return Rect(origin[0], origin[1], origin[0] + width, origin[1] + height)
    }

    private fun OnboardingPagerDeviceFixture.microphoneRow(viewport: ScrollView, label: String): Button =
        views().filterIsInstance<Button>().single { view ->
            view.text.toString().lineSequence().firstOrNull() == label &&
                generateSequence(view.parent as? View) { it.parent as? View }
                    .filterIsInstance<ScrollView>().firstOrNull() === viewport
        }

    @Test fun compactViewportClipsMeaningfulRowBoundsAndHidesFullyOffscreenRows() {
        withOnboardingPager(0, 280, 180, false) {
            runOnDeviceMain {
                val viewport = pageScroll()
                val microphone = activity.getString(R.string.onboarding_microphone_title)
                val row = microphoneRow(viewport, microphone)
                val visible = viewport.frameOnScreen()
                viewport.scrollBy(0, row.frameOnScreen().top - visible.top)
                val initial = requireNotNull(row.createAccessibilityNodeInfo())
                assertTrue(initial.isVisibleToUser)
                assertTrue(listOf(initial.text, initial.contentDescription).any { it?.contains(microphone) == true })
                val original = row.frameOnScreen()
                val exposedHeight = minOf(original.height() / 2, visible.height() / 2)
                assertTrue(exposedHeight > 0)
                viewport.scrollBy(0, original.bottom - exposedHeight - visible.top)
                val clipped = row.frameOnScreen()
                assertTrue("row must straddle viewport top", clipped.top < visible.top && clipped.bottom > visible.top)
                // This 88dp row already exceeds the 48dp minimum. At the top edge each
                // clipping layer preserves up to half the minimum above its own top.
                val minimum = 48f * host.resources.displayMetrics.density
                assertTrue(clipped.height() >= minimum && clipped.width() >= minimum)
                for (layer in listOf<View>(viewport, pager, host)) {
                    val frame = layer.frameOnScreen()
                    clipped.top = maxOf(clipped.top, (frame.top - minimum / 2f).roundToInt())
                }
                // Source traversal starts with the host area. The fixed Continue action
                // is visited before the page body and consumes only its semantic bounds.
                val remaining = Region(host.frameOnScreen())
                val continueLabel = activity.getString(R.string.onboarding_continue)
                val footer = views().filterIsInstance<Button>().single { button ->
                    button.text.toString() == continueLabel &&
                        generateSequence(button.parent as? View) { it.parent as? View }.none { it === viewport } &&
                        button.createAccessibilityNodeInfo()?.isVisibleToUser == true
                }
                val footerBounds = Rect()
                requireNotNull(footer.createAccessibilityNodeInfo()).getBoundsInScreen(footerBounds)
                remaining.op(footerBounds, Region.Op.DIFFERENCE)
                assertTrue(remaining.op(clipped, Region.Op.INTERSECT))
                val partial = requireNotNull(row.createAccessibilityNodeInfo())
                assertTrue(partial.isVisibleToUser)
                val bounds = Rect()
                partial.getBoundsInScreen(bounds)
                assertEquals("uncovered semantic bounds of the mounted action", remaining.bounds, bounds)

                viewport.scrollBy(0, row.frameOnScreen().bottom - visible.top + 1)
                assertTrue("row must be fully outside viewport", row.frameOnScreen().bottom <= visible.top)
                assertFalse(row.createAccessibilityNodeInfo()?.isVisibleToUser == true)
                assertEquals(0, step)
            }
        }
    }

    @Test fun laterMeaningfulPermissionActionSubtractsOnlyItsCoveredArea() {
        withOnboardingPager(0, 360, 640, false) {
            runOnDeviceMain {
                val viewport = pageScroll()
                val row = microphoneRow(viewport, activity.getString(R.string.onboarding_microphone_title))
                viewport.scrollBy(0, row.frameOnScreen().top - viewport.frameOnScreen().top)
                val parent = row.parent as ViewGroup
                val above = (parent.indexOfChild(row) + 1 until parent.childCount)
                    .map { parent.getChildAt(it) }.filterIsInstance<Button>().first { it.text.isNotBlank() }
                fun bounds(view: View): Rect {
                    val node = requireNotNull(view.createAccessibilityNodeInfo())
                    assertTrue(node.isVisibleToUser)
                    return Rect().also(node::getBoundsInScreen)
                }
                val original = bounds(row)
                val saved = Rect(above.left, above.top, above.right, above.bottom)
                val rowLayout = Rect(row.left, row.top, row.right, row.bottom)
                try {
                    // Keep both real semantic siblings in their mounted draw order. Move
                    // the later action over the right half, then over the entire first row.
                    val middle = row.left + row.width / 2
                    above.layout(middle, row.top, row.right, row.bottom)
                    val cover = bounds(above)
                    val remaining = Region(original)
                    assertTrue(Rect.intersects(original, cover))
                    assertTrue(remaining.op(cover, Region.Op.DIFFERENCE))
                    assertTrue(remaining.bounds.width() < original.width())
                    assertEquals(remaining.bounds, bounds(row))

                    above.layout(row.left, row.top, row.right, row.bottom)
                    assertTrue(bounds(above).contains(original))
                    assertFalse(row.createAccessibilityNodeInfo()?.isVisibleToUser == true)

                    val density = host.resources.displayMetrics.density
                    fun dp(value: Int) = (value * density).roundToInt()
                    val cx = rowLayout.centerX()
                    val cy = rowLayout.centerY()
                    fun expectedTarget(view: View): Rect {
                        val box = view.frameOnScreen()
                        val horizontal = ((48f * density - box.width()) / 2).coerceAtLeast(0f)
                        val vertical = ((48f * density - box.height()) / 2).coerceAtLeast(0f)
                        return Rect((box.left - horizontal).roundToInt(), (box.top - vertical).roundToInt(),
                            (box.right + horizontal).roundToInt(), (box.bottom + vertical).roundToInt())
                    }
                    for ((halfWidth, halfHeight) in listOf(10 to 30, 30 to 10)) {
                        row.layout(cx - dp(halfWidth), cy - dp(halfHeight), cx + dp(halfWidth), cy + dp(halfHeight))
                        above.layout(saved.left, saved.top, saved.right, saved.bottom)
                        assertEquals("Expand only the undersized axis", expectedTarget(row), bounds(row))
                        // The later sibling is narrower than its target. Its expanded edge
                        // covers more of the row than its painted 8dp width.
                        above.layout(cx + dp(16), cy - dp(32), cx + dp(24), cy + dp(32))
                        val uncovered = Region(expectedTarget(row))
                        assertTrue(uncovered.op(expectedTarget(above), Region.Op.DIFFERENCE))
                        assertEquals(uncovered.bounds, bounds(row))
                    }
                } finally {
                    row.layout(rowLayout.left, rowLayout.top, rowLayout.right, rowLayout.bottom)
                    above.layout(saved.left, saved.top, saved.right, saved.bottom)
                }
            }
        }
    }
}
