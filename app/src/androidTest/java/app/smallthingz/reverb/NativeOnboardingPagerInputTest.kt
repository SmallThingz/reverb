package app.smallthingz.reverb

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.MotionEvent
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class NativeOnboardingPagerInputTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun <T : Any> onMain(read: () -> T): T {
        var result: T? = null
        runOnDeviceMain { result = read() }
        return requireNotNull(result)
    }

    private fun OnboardingPagerDeviceFixture.control(label: Int): TextView? {
        val text = activity.getString(label)
        return views().filterIsInstance<TextView>().singleOrNull {
            it.text.toString().lineSequence().first() == text && it.isClickable && it.isEnabled && it.isShown
        }
    }

    private fun bounds(view: View): Rect {
        val rect = Rect()
        assertTrue("Control has visible bounds", view.getLocalVisibleRect(rect))
        val origin = IntArray(2)
        view.getLocationOnScreen(origin)
        rect.offset(origin[0], origin[1])
        return rect
    }

    private fun pointer(down: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            instrumentation.sendPointerSync(event)
        } finally { event.recycle() }
    }

    private fun drag(x: Float, y: Float, dx: Float, dy: Float, cancel: Boolean = false,
                     held: () -> Unit = {}) {
        val down = SystemClock.uptimeMillis()
        pointer(down, MotionEvent.ACTION_DOWN, x, y)
        var lastX = x
        var lastY = y
        var finished = false
        try {
            for (i in 1..8) {
                SystemClock.sleep(16)
                lastX = x + dx * i / 8
                lastY = y + dy * i / 8
                pointer(down, MotionEvent.ACTION_MOVE, lastX, lastY)
            }
            held()
            finished = true
            pointer(down, if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, lastX, lastY)
        } finally {
            if (!finished) pointer(down, MotionEvent.ACTION_CANCEL, lastX, lastY)
        }
    }

    private fun commitSwipe(rtl: Boolean, forward: Boolean) = withOnboardingPager(1, 320, 420, rtl) {
        await("buffer page") { step == 1 && control(R.string.onboarding_one_shot_title) != null }
        val rect = onMain { bounds(pageScroll()) }
        val leftward = forward != rtl
        val x = rect.left + rect.width() * (if (leftward) .83f else .17f)
        val dx = rect.width() * (if (leftward) -.66f else .66f)
        val before = onMain { actions.toList() }
        drag(x, rect.top + rect.height() * .12f, dx, 0f)
        val destination = if (forward) 2 else 0
        await("horizontal drag settled on step $destination") {
            step == destination && views().filterIsInstance<TextView>().none {
                it.text.toString().lineSequence().first() == activity.getString(R.string.onboarding_one_shot_title) &&
                    it.isShown && it.getLocalVisibleRect(Rect())
            }
        }
        runOnDeviceMain {
            assertFalse("A drag cannot activate the original child", actions.drop(before.size).any { it.startsWith("buffer.") })
        }
    }

    @Test fun forwardSwipeLtr() = commitSwipe(false, true)
    @Test fun backwardSwipeLtr() = commitSwipe(false, false)
    @Test fun forwardSwipeRtl() = commitSwipe(true, true)
    @Test fun backwardSwipeRtl() = commitSwipe(true, false)

    private fun OnboardingPagerDeviceFixture.legacyEdgePainted(left: Boolean): Boolean {
        val width = pager.width
        val height = pager.height
        val target = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        var before: android.graphics.Bitmap? = null
        try {
            target.eraseColor(android.graphics.Color.BLACK)
            val canvas = object : android.graphics.Canvas(target) {
                private var rotated = false
                override fun rotate(degrees: Float) {
                    super.rotate(degrees)
                    rotated = saveCount == 2 && degrees == (if (left) 270f else 90f)
                }
                override fun translate(dx: Float, dy: Float) {
                    super.translate(dx, dy)
                    if (rotated && saveCount == 2 && dx == (if (left) -height.toFloat() else 0f) &&
                        dy == (if (left) 0f else -width.toFloat())) {
                        before?.recycle()
                        before = target.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    }
                    rotated = false
                }
            }
            pager.draw(canvas)
            return before?.let { !it.sameAs(target) } == true
        } finally {
            before?.recycle()
            target.recycle()
        }
    }

    private fun swipePastEdge(initial: Int, rtl: Boolean) = withOnboardingPager(initial, 320, 420, rtl) {
        val rect = onMain { bounds(pageScroll()) }
        val towardLeft = (initial == 2) != rtl
        val x = rect.left + rect.width() * if (towardLeft) .8f else .2f
        val dx = rect.width() * if (towardLeft) -.6f else .6f
        val legacy = android.os.Build.VERSION.SDK_INT < 31
        if (legacy) runOnDeviceMain { assertFalse(legacyEdgePainted(left = !towardLeft)) }
        drag(x, rect.exactCenterY(), dx, 0f) {
            runOnDeviceMain {
                if (legacy) assertTrue("Framework glow adds paint at the pulled edge", legacyEdgePainted(left = !towardLeft))
                assertEquals(initial, pager.currentPage)
                assertEquals(0f, pager.currentPageOffsetFraction, .0001f)
            }
        }
        instrumentation.waitForIdleSync()
        runOnDeviceMain {
            assertEquals(initial, pager.settledPage)
            assertEquals(initial, step)
            assertTrue(actions.isEmpty())
        }
    }

    @Test fun reversingALegacyGlowMovesThePageBeforeTheFingerReturnsToItsOrigin() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT < 31)
        for (rtl in listOf(false, true)) withOnboardingPager(0, 320, 420, rtl) {
            val rect = onMain { bounds(pageScroll()) }
            val outward = if (rtl) -1f else 1f
            val x = rect.exactCenterX()
            val y = rect.exactCenterY()
            val down = SystemClock.uptimeMillis()
            pointer(down, MotionEvent.ACTION_DOWN, x, y)
            try {
                for (i in 1..4) pointer(down, MotionEvent.ACTION_MOVE, x + outward * rect.width() * i / 12f, y)
                runOnDeviceMain { assertEquals(0f, pager.currentPageOffsetFraction, 0f) }
                // A glow has no stretch distance. This inward movement belongs to the page.
                pointer(down, MotionEvent.ACTION_MOVE, x + outward * rect.width() / 6f, y)
                runOnDeviceMain {
                    assertEquals(0, pager.currentPage)
                    assertTrue(pager.currentPageOffsetFraction > .1f)
                }
            } finally {
                pointer(down, MotionEvent.ACTION_CANCEL, x + outward * rect.width() / 6f, y)
            }
        }
    }

    private fun contactEvent(down: Long, time: Long, action: Int, touchY: Float,
                             contacts: Array<out Pair<Int, Float>>, source: Int = InputDevice.SOURCE_TOUCHSCREEN,
                             tool: Int = MotionEvent.TOOL_TYPE_FINGER, buttons: Int = 0): MotionEvent {
        val properties = Array(contacts.size) { i -> MotionEvent.PointerProperties().apply {
            id = contacts[i].first
            toolType = tool
        } }
        val coords = Array(contacts.size) { i -> MotionEvent.PointerCoords().apply {
            x = contacts[i].second
            y = touchY
            pressure = 1f
            size = 1f
        } }
        return MotionEvent.obtain(down, time, action, contacts.size,
            properties, coords, 0, buttons, 1f, 1f, 0, 0, source, 0)
    }

    @Test fun horizontalTouchAtSlopCancelsTheChildBeforeThePageMoves() {
        for (direction in listOf(-1, 1)) withOnboardingPager(1, 320, 420, false) {
            val label = R.string.onboarding_one_shot_title
            await("visible buffer control") { control(label)?.getLocalVisibleRect(Rect()) == true }
            runOnDeviceMain {
                val child = requireNotNull(control(label))
                val box = bounds(child)
                val decor = IntArray(2).also(activity.window.decorView::getLocationOnScreen)
                val x = box.exactCenterX() - decor[0]
                val y = box.exactCenterY() - decor[1]
                val slop = ViewConfiguration.get(activity).scaledTouchSlop
                val down = SystemClock.uptimeMillis() - 64
                val received = mutableListOf<Int>()
                child.setOnTouchListener { _, event -> received.add(event.actionMasked); true }
                fun send(action: Int, distance: Int, ms: Long) {
                    val event = contactEvent(down, down + ms, action, y, arrayOf(0 to (x + direction * distance)))
                    try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                try {
                    send(MotionEvent.ACTION_DOWN, 0, 0)
                    send(MotionEvent.ACTION_MOVE, slop - 1, 16)
                    assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE), received)
                    assertEquals(false, lastPosition?.moving)
                    send(MotionEvent.ACTION_MOVE, slop, 32)
                    assertEquals(MotionEvent.ACTION_CANCEL, received.last())
                    assertEquals(true, lastPosition?.moving)
                    assertEquals(0f, pager.currentPageOffsetFraction, 0f)
                    send(MotionEvent.ACTION_MOVE, slop + 4, 48)
                    assertTrue(pager.currentPageOffsetFraction * direction < 0f)
                } finally {
                    try { send(MotionEvent.ACTION_CANCEL, slop + 4, 64) }
                    finally { child.setOnTouchListener(null) }
                }
            }
        }
    }

    @Test fun mouseDragStaysWithTheBufferControl() = withOnboardingPager(1, 320, 420, false) {
        val label = R.string.onboarding_one_shot_title
        await("visible buffer control") { control(label)?.getLocalVisibleRect(Rect()) == true }
        runOnDeviceMain {
            val child = requireNotNull(control(label))
            val box = bounds(child)
            val decor = IntArray(2).also(activity.window.decorView::getLocationOnScreen)
            val x = box.exactCenterX() - decor[0]
            val y = box.exactCenterY() - decor[1]
            val actionsSeen = mutableListOf<Int>()
            child.setOnTouchListener { _, event ->
                actionsSeen.add(event.actionMasked)
                true
            }
            try {
                val down = SystemClock.uptimeMillis() - 32
                fun send(action: Int, offset: Float, ms: Long) {
                    val event = contactEvent(down, down + ms, action, y, arrayOf(0 to (x + offset)),
                        InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE,
                        if (action == MotionEvent.ACTION_UP) 0 else MotionEvent.BUTTON_PRIMARY)
                    try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, 0f, 0)
                send(MotionEvent.ACTION_MOVE, -pageScroll().width * .4f, 16)
                send(MotionEvent.ACTION_UP, -pageScroll().width * .4f, 32)
                assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), actionsSeen)
                assertEquals(1, pager.currentPage)
                assertEquals(0f, pager.currentPageOffsetFraction, 0f)
            } finally {
                child.setOnTouchListener(null)
            }
        }
    }

    @Test fun selectedHistoryAcrossHandoffDecidesTheSnap() {
        for (rtl in listOf(false, true)) for (releaseDelay in listOf(1L, 41L)) {
            withOnboardingPager(1, 320, 420, rtl) {
                val expected = if (releaseDelay == 1L) 2 else 1
                runOnDeviceMain {
                    val rect = bounds(pageScroll())
                    val decor = IntArray(2).also(activity.window.decorView::getLocationOnScreen)
                    val first = rect.exactCenterX() - decor[0]
                    val y = rect.exactCenterY() - decor[1]
                    val forward = rect.width() * (if (rtl) 1f else -1f)
                    val second = first + .32f * forward
                    val down = SystemClock.uptimeMillis() - 100L
                    fun send(ms: Long, action: Int, rowY: Float, vararg contacts: Pair<Int, Float>) {
                        val e = contactEvent(down, down + ms, action, rowY, contacts)
                        try { activity.dispatchTouchEvent(e) } finally { e.recycle() }
                    }
                    send(0L, MotionEvent.ACTION_DOWN, y, 4 to first)
                    send(10L, MotionEvent.ACTION_MOVE, y, 4 to first + .10f * forward)
                    val moved = first + .15f * forward
                    send(20L, MotionEvent.ACTION_MOVE, y, 4 to moved)
                    send(21L, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        y, 4 to moved, 9 to second)
                    send(24L, MotionEvent.ACTION_POINTER_UP, y, 4 to moved, 9 to second)
                    // The new owner's first movement is purely vertical. Its own X history is flat.
                    send(30L, MotionEvent.ACTION_MOVE, y + 2f, 9 to second)
                    assertEquals(1, pager.currentPage)
                    assertTrue(pager.currentPageOffsetFraction in .01f..0.2f)
                    send(30L + releaseDelay, MotionEvent.ACTION_UP, y + 2f, 9 to second)
                }
                await("selected-contact release settled on $expected") {
                    step == expected && pager.settledPage == expected && lastPosition?.moving == false
                }
                runOnDeviceMain { assertTrue(actions.isEmpty()) }
            }
        }
    }

    @Test fun activeDragContinuesAcrossPointerHandoff() {
        for (rtl in listOf(false, true)) withOnboardingPager(1, 320, 420, rtl) {
            val rect = onMain { bounds(pageScroll()) }
            val touchY = rect.exactCenterY()
            val direction = if (rtl) 1f else -1f
            val width = rect.width().toFloat()
            val first = rect.exactCenterX()
            val second = first - direction * .32f * width
            val down = SystemClock.uptimeMillis()
            val before = onMain { actions.toList() }
            var held = emptyList<Pair<Int, Float>>()
            fun send(action: Int, vararg contacts: Pair<Int, Float>) {
                val event = contactEvent(down, SystemClock.uptimeMillis(), action, touchY, contacts)
                try {
                    instrumentation.sendPointerSync(event)
                    held = when (event.actionMasked) {
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> emptyList()
                        MotionEvent.ACTION_POINTER_UP -> contacts.filterIndexed { i, _ -> i != event.actionIndex }
                        else -> contacts.toList()
                    }
                } finally { event.recycle() }
            }
            fun position() = onMain { pager.currentPage + pager.currentPageOffsetFraction }
            try {
                send(MotionEvent.ACTION_DOWN, 4 to first)
                val x = first + direction * .18f * width
                send(MotionEvent.ACTION_MOVE, 4 to x)
                val start = position()
                assertTrue(start > 1.05f)
                send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    4 to x, 9 to second)
                send(MotionEvent.ACTION_MOVE, 4 to x, 9 to second - direction * .05f * width)
                assertEquals("The other finger does not drive the page", start, position(), 2f / width)
                val moved = x + direction * .08f * width
                send(MotionEvent.ACTION_MOVE, 4 to moved, 9 to second)
                val beforeLift = position()
                assertEquals(start + .08f, beforeLift, 2f / width)
                send(MotionEvent.ACTION_POINTER_UP, 4 to moved, 9 to second)
                assertEquals("Changing owners has zero travel", beforeLift, position(), 2f / width)
                val end = second + direction * .10f * width
                send(MotionEvent.ACTION_MOVE, 9 to end)
                assertEquals(beforeLift + .10f, position(), 2f / width)
                send(MotionEvent.ACTION_UP, 9 to end)
            } finally {
                if (held.isNotEmpty()) send(MotionEvent.ACTION_CANCEL, *held.toTypedArray())
            }
            await("handoff settled after the last up") { lastPosition?.moving == false }
            runOnDeviceMain { assertEquals(before, actions) }
        }
    }

    @Test fun firstPageRejectsOutwardSwipeLtr() = swipePastEdge(0, false)
    @Test fun firstPageRejectsOutwardSwipeRtl() = swipePastEdge(0, true)
    @Test fun lastPageRejectsOutwardSwipeLtr() = swipePastEdge(2, false)
    @Test fun lastPageRejectsOutwardSwipeRtl() = swipePastEdge(2, true)

    private fun cancelledDrag(rtl: Boolean) = withOnboardingPager(1, 320, 420, rtl) {
        val label = R.string.onboarding_one_shot_title
        await("visible interactive child") { control(label)?.getLocalVisibleRect(Rect()) == true }
        val child = onMain { requireNotNull(control(label)) }
        val rect = onMain { bounds(child) }
        fun physicalX() = IntArray(2).also { child.getLocationOnScreen(it) }[0]
        val original = onMain { physicalX() }
        val before = onMain { actions.toList() }
        val pageWidth = onMain { pager.width }
        val dx = pageWidth * (if (rtl) .34f else -.34f)
        var displacement = 0
        drag(rect.exactCenterX(), rect.exactCenterY(), dx, 0f, cancel = true) {
            instrumentation.waitForIdleSync()
            displacement = onMain {
                val live = requireNotNull(lastPosition)
                assertTrue(live.visible)
                assertTrue(live.moving)
                assertTrue("Forward drag has positive logical offset", live.offset > 0f && live.offset < .5f)
                assertEquals(1, live.page)
                assertEquals(1, pager.currentPage)
                assertEquals(1, pager.settledPage)
                val state = screen.saveState()
                val saved = requireNotNull(state.getBundle("native_onboarding_viewport"))
                assertEquals(pager.settledPage, state.getInt("step"))
                assertEquals(live.page, saved.getInt("page"))
                assertEquals(live.offset, saved.getFloat("offset"), .0001f)
                val checked = model.pages[1].items.single { it.id == "buffer.one" }.checked
                child.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null)
                assertEquals(before, actions)
                assertEquals(checked, model.pages[1].items.single { it.id == "buffer.one" }.checked)
                val delta = physicalX() - original
                assertEquals("Reported offset matches physical displacement", live.offset, abs(delta) / pageWidth.toFloat(),
                    1.5f / pageWidth)
                delta
            }
        }
        await("cancelled gesture restored the original child and page") {
            step == 1 && lastPosition?.let { it.visible && !it.moving && it.page == 1 && it.offset == 0f } == true &&
                control(label)?.let { abs(IntArray(2).also(it::getLocationOnScreen)[0] - original) <= 1 } == true
        }
        runOnDeviceMain {
            assertEquals(1, pager.currentPage)
            assertEquals(1, pager.settledPage)
            val saved = requireNotNull(screen.saveState().getBundle("native_onboarding_viewport"))
            assertEquals(1, saved.getInt("page"))
            assertEquals(0f, saved.getFloat("offset"), 0f)
            assertEquals("The child must not click after a cancelled drag", before, actions)
            assertTrue("The page must track the held finger before cancellation", displacement * dx > 0)
        }
    }

    @Test fun cancelledLeftwardChildDragRestoresPageLtr() = cancelledDrag(false)
    @Test fun cancelledRightwardChildDragRestoresPageRtl() = cancelledDrag(true)

    @Test fun tapBelongsToBufferControl() = withOnboardingPager(1, 320, 420, false) {
        val label = R.string.onboarding_one_shot_title
        await("visible buffer control") { control(label)?.getLocalVisibleRect(Rect()) == true }
        val rect = onMain { bounds(requireNotNull(control(label))) }
        val before = onMain { actions.size }
        val down = SystemClock.uptimeMillis()
        pointer(down, MotionEvent.ACTION_DOWN, rect.exactCenterX(), rect.exactCenterY())
        pointer(down, MotionEvent.ACTION_UP, rect.exactCenterX(), rect.exactCenterY())
        await("child tap delivered") { actions.size > before }
        runOnDeviceMain {
            assertEquals(listOf("buffer.one"), actions.drop(before))
            assertEquals(1, step)
        }
    }

    @Test fun verticalDragScrollsWithinPermissionPage() = withOnboardingPager(0, 300, 200, false) {
        await("scrollable permission page") { pageScroll().canScrollVertically(1) }
        val rect = onMain { bounds(pageScroll()) }
        val initial = onMain { pageScroll().scrollY }
        val before = onMain { actions.toList() }
        drag(rect.exactCenterX(), rect.top + rect.height() * .8f, 0f, -rect.height() * .6f)
        await("permission page scrolled") { pageScroll().scrollY > initial }
        runOnDeviceMain {
            assertEquals(0, step)
            assertEquals(before, actions)
        }
    }

    private fun key(code: Int) {
        instrumentation.sendKeyDownUpSync(code)
        instrumentation.waitForIdleSync()
    }

    private fun OnboardingPagerDeviceFixture.tabTo(label: Int) {
        val limit = onMain { views().count { it.isFocusable } + 2 }
        repeat(limit) {
            if (onMain { control(label)?.isFocused == true }) return
            key(KeyEvent.KEYCODE_TAB)
        }
        runOnDeviceMain { assertTrue("Tab reaches ${activity.getString(label)}", control(label)?.isFocused == true) }
    }

    @Test fun disablingAndReenablingContinueRetiresHeldSpaceWithoutReplacingTheFooter() =
        withOnboardingPager(1, 320, 480, false) {
            fun next() = requireNotNull(host.findViewWithTag<View>("next"))
            fun toggle(id: String, label: Int, checked: Boolean) {
                val needsChange = onMain { model.pages[1].items.single { it.id == id }.checked != checked }
                if (!needsChange) return
                runOnDeviceMain {
                    assertTrue(requireNotNull(control(label)).performAccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
                }
                await("buffer $id checked=$checked") { model.pages[1].items.single { it.id == id }.checked == checked }
            }
            toggle("buffer.one", R.string.onboarding_one_shot_title, true)
            toggle("buffer.loop", R.string.onboarding_looping_title, false)
            instrumentation.setInTouchMode(false)
            val footer = onMain { next().also { assertTrue(it.requestFocus()) } }
            val held = KeyEvent(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_SPACE, 0)
            instrumentation.sendKeySync(held)
            try {
                toggle("buffer.one", R.string.onboarding_one_shot_title, false)
                await("disabled retained Continue") { next() === footer && !footer.isEnabled }
                runOnDeviceMain {
                    assertFalse(footer.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
                }
                toggle("buffer.one", R.string.onboarding_one_shot_title, true)
                await("reenabled retained Continue") { next() === footer && footer.isEnabled }
                runOnDeviceMain { assertTrue(footer.requestFocus()) }
            } finally {
                instrumentation.sendKeySync(KeyEvent.changeAction(held, KeyEvent.ACTION_UP))
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                assertFalse("next" in actions)
                assertEquals(1, step)
            }
            key(KeyEvent.KEYCODE_SPACE)
            await("fresh Space activates Continue once") { step == 2 && actions.count { it == "next" } == 1 }
        }

    @Test fun cancellingBackDoesNotRearmTheHeldContinueKey() = withOnboardingPager(1, 320, 480, false) {
        fun next() = requireNotNull(host.findViewWithTag<View>("next"))
        if (!onMain { next().isEnabled }) {
            runOnDeviceMain {
                assertTrue(requireNotNull(control(R.string.onboarding_one_shot_title))
                    .performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            await("Continue enabled on Buffers") { next().isEnabled }
        }
        instrumentation.setInTouchMode(false)
        val footer = onMain { next().also { assertTrue(it.requestFocus()) } }
        val before = onMain { actions.toList() }
        val held = KeyEvent(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_SPACE, 0)
        instrumentation.sendKeySync(held)
        try {
            runOnDeviceMain {
                assertTrue(footer.isFocused)
                assertEquals(before, actions)
                val back = app.smallthingz.nativecomponents.reverb.NativeOnboardingBack(screen, window::mountedOnboardingPager)
                try {
                    assertTrue(back.start(androidx.activity.BackEventCompat(0f, 0f, .4f, androidx.activity.BackEventCompat.EDGE_LEFT)))
                    assertEquals(pager.width * .4f, pager.getChildAt(1).translationX, .001f)
                } finally { back.cancel() }
            }
            await("same enabled Continue after predictive cancellation") {
                step == 1 && pager.admitsActions && next() === footer && footer.isEnabled &&
                    pager.getChildAt(1).translationX == 0f
            }
            runOnDeviceMain { assertTrue(footer.requestFocus()) }
        } finally {
            instrumentation.sendKeySync(KeyEvent.changeAction(held, KeyEvent.ACTION_UP))
        }
        instrumentation.waitForIdleSync()
        runOnDeviceMain {
            assertEquals(before, actions)
            assertEquals(1, step)
            assertSame(footer, next())
            assertTrue(footer.isFocused)
        }
        key(KeyEvent.KEYCODE_SPACE)
        await("fresh key owns one navigation") { step == 2 && actions.drop(before.size) == listOf("next") }
    }

    @Test fun tabAndShiftTabTraverseBufferChoicesWithoutActivatingThem() = withOnboardingPager(1, 320, 340, false) {
        val first = R.string.onboarding_one_shot_title
        val second = R.string.onboarding_looping_title
        await("both buffer controls") { control(first) != null && control(second) != null }
        val before = onMain { actions.toList() }
        tabTo(first)
        key(KeyEvent.KEYCODE_TAB)
        await("Tab focused the next buffer") { control(second)?.isFocused == true }
        val down = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            instrumentation.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), action,
                KeyEvent.KEYCODE_TAB, 0, KeyEvent.META_SHIFT_ON))
        }
        await("Shift-Tab restored the previous buffer focus") { control(first)?.isFocused == true }
        runOnDeviceMain {
            assertEquals(1, step)
            assertEquals(before, actions)
        }
    }

    @Test fun pageKeysAndVerticalDpadMoveFocusInsideTheBufferPage() = withOnboardingPager(1, 320, 480, false) {
        val one = R.string.onboarding_one_shot_title
        val loop = R.string.onboarding_looping_title
        instrumentation.setInTouchMode(false)
        runOnDeviceMain { assertTrue(requireNotNull(control(one)).requestFocus()) }
        for ((code, target) in listOf(KeyEvent.KEYCODE_DPAD_DOWN to loop, KeyEvent.KEYCODE_DPAD_UP to one,
                KeyEvent.KEYCODE_PAGE_DOWN to loop, KeyEvent.KEYCODE_PAGE_UP to one)) {
            key(code)
            await("key $code moves focus inside the current page") { step == 1 && control(target)?.isFocused == true }
        }
        runOnDeviceMain { assertTrue(actions.isEmpty()) }
    }

    @Test fun downAtEndOfVerticalGroupDoesNotGenerateTheNextHorizontalPage() =
        withOnboardingPager(1, 320, 480, false) {
            instrumentation.setInTouchMode(false)
            runOnDeviceMain { assertTrue(requireNotNull(control(R.string.onboarding_looping_title)).requestFocus()) }
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                assertEquals(1, pager.currentPage)
                assertEquals(1, pager.settledPage)
                assertNull(model.targetPage)
                assertTrue(actions.isEmpty())
            }
        }

    private fun horizontalFocus(rtl: Boolean) = withOnboardingPager(1, 320, 480, rtl) {
        instrumentation.setInTouchMode(false)
        runOnDeviceMain { assertTrue(requireNotNull(control(R.string.onboarding_one_shot_title)).requestFocus()) }
        key(if (rtl) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
        await("physical forward arrow brings the next body and its focused action into view") {
            val focused = activity.currentFocus
            step == 2 && focused != null && focused.isClickable && focused.getLocalVisibleRect(Rect()) &&
                generateSequence(focused.parent as? View) { it.parent as? View }.any { it === pageScroll() }
        }
        runOnDeviceMain { assertTrue(actions.isEmpty()) }
    }

    @Test fun rightArrowFocusCrossesIntoTheNextPageLtr() = horizontalFocus(false)
    @Test fun leftArrowFocusCrossesIntoTheNextPageRtl() = horizontalFocus(true)

    private fun acrossBodyBoundary(code: Int) = withOnboardingPager(1, 320, 420, false) {
        val loop = R.string.onboarding_looping_title
        await("Looping control is ready") { control(loop)?.isFocusable == true }
        instrumentation.setInTouchMode(false)
        runOnDeviceMain {
            assertTrue(requireNotNull(control(loop)).requestFocus())
            assertSame(control(loop), activity.currentFocus)
        }
        val before = onMain { actions.toList() }
        key(code)
        await("keyboard placed the Audio page and focused its first eligible body control") {
            if (step != 2) return@await false
            // Output compression precedes silence. Its level control is only published
            // with compression enabled, when the compression toggle itself is eligible.
            val first = listOf(R.string.output_compression, R.string.silence_title)
                .firstNotNullOfOrNull { control(it)?.takeIf { view -> view.isFocusable } }
            first != null && first === activity.currentFocus && first.getLocalVisibleRect(Rect())
        }
        runOnDeviceMain {
            assertEquals(2, pager.settledPage)
            assertEquals("Moving focus must not activate a body or footer action", before, actions)
        }
    }

    @Test fun tabFromLastBufferControlFocusesFirstAudioControl() = acrossBodyBoundary(KeyEvent.KEYCODE_TAB)

    @Test fun navigateNextFromLastBufferControlFocusesFirstAudioControl() =
        acrossBodyBoundary(KeyEvent.KEYCODE_NAVIGATE_NEXT)

    @Test fun keyboardActivatesFocusedBodyAndFooterControlsOnSuccessivePages() = withOnboardingPager(0, 320, 340, false) {
        val next = R.string.onboarding_continue
        await("enabled Continue") { control(next) != null }
        val before = onMain { actions.size }
        instrumentation.setInTouchMode(false)
        runOnDeviceMain { assertTrue(requireNotNull(control(next)).requestFocus()) }
        key(KeyEvent.KEYCODE_ENTER)
        await("Buffers page opened by keyboard") { step == 1 && control(R.string.onboarding_one_shot_title) != null }
        runOnDeviceMain { assertTrue(requireNotNull(control(R.string.onboarding_one_shot_title)).requestFocus()) }
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        await("focused buffer received activation") { actions.drop(before).contains("buffer.one") }
        runOnDeviceMain { assertTrue(requireNotNull(control(R.string.onboarding_back)).requestFocus()) }
        key(KeyEvent.KEYCODE_SPACE)
        await("keyboard returned to Permissions") { step == 0 && control(next) != null }
        runOnDeviceMain {
            assertEquals(listOf("next", "buffer.one", "back"), actions.drop(before))
        }
    }

    @Test fun spaceStartedInsideBackCannotCompleteAfterCancellation() = withOnboardingPager(1, 320, 480, false) {
        fun next() = requireNotNull(host.findViewWithTag<View>("next"))
        if (!onMain { next().isEnabled }) {
            runOnDeviceMain {
                assertTrue(requireNotNull(control(R.string.onboarding_one_shot_title))
                    .performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            await("Continue enabled on Buffers") { next().isEnabled }
        }
        instrumentation.setInTouchMode(false)
        val footer = onMain { next().also { assertTrue(it.requestFocus()) } }
        val before = onMain { actions.toList() }
        runOnDeviceMain {
            val time = SystemClock.uptimeMillis()
            val down = KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, 0)
            val back = app.smallthingz.nativecomponents.reverb.NativeOnboardingBack(screen, window::mountedOnboardingPager)
            // One UI turn: no deferred model publication between admission, new DOWN and cancellation.
            try {
                try {
                    assertTrue(back.start(androidx.activity.BackEventCompat(0f, 0f, .4f, androidx.activity.BackEventCompat.EDGE_LEFT)))
                    assertEquals(pager.width * .4f, pager.getChildAt(1).translationX, .001f)
                    activity.dispatchKeyEvent(down)
                } finally { back.cancel() }
                assertSame(footer, next())
                assertTrue(footer.requestFocus())
            } finally {
                activity.dispatchKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
            }
        }
        instrumentation.waitForIdleSync()
        runOnDeviceMain {
            assertEquals(before, actions)
            assertEquals(1, step)
            assertSame(footer, next())
            assertTrue(footer.isFocused)
        }
        key(KeyEvent.KEYCODE_SPACE)
        await("fresh key owns one navigation") { step == 2 && actions.drop(before.size) == listOf("next") }
    }
}
