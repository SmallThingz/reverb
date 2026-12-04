package app.smallthingz.reverb.nativeui

import android.animation.ValueAnimator
import android.app.Application
import android.graphics.Picture
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.reverb.HomeClearServiceShadow
import app.smallthingz.reverb.HomeRecorderFixture
import app.smallthingz.reverb.NativeMotionEvents
import app.smallthingz.reverb.NativeScreenMotion
import app.smallthingz.reverb.RetentionMode
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi", shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
@LooperMode(LooperMode.Mode.PAUSED)
class HomeDragInputOwnershipTest : HomeRecorderFixture() {
    private val host = NativeScreenMotion(activity)
    private val layer = FrameLayout(activity)
    private val touch = NativeMotionEvents(host::dispatchTouchEvent)
    private val child get() = layer.getChildAt(0) as NativeMeasuredBlob
    private val actions = mutableListOf<String>()
    private val moves = mutableListOf<Float>()
    private lateinit var service: HomeClearServiceShadow
    private var reads = 0
    private lateinit var source: String
    private val target get() = if (source == "one") "loop" else "one"
    private val endX get() = if (source == "one") 50f else 350f

    @Before fun mountWindow() {
        host.admitsHome = { x, y -> !blob.hit(x, y) }
        host.admitsHomeOrigin = { true }
        host.preview = { Picture() }
        host.navigate = { error("Blob stream opened parent panel $it") }
        host.content.addView(layer, FrameLayout.LayoutParams(400, 200))
        activity.setContentView(host)
        val recorder = recorder()
        connect(recorder)
        service = Shadow.extract(recorder)
        publish(false)
    }

    private fun publish(saving: Boolean) {
        if (reads == service.reads.size) poll()
        assertTrue("Expected a recorder state request", reads < service.reads.size)
        while (reads < service.reads.size) service.reads[reads++].state(
            1, false, null, 0f, 0L, 0f, 0L, true, false, true, RetentionMode.TIME, saving)
        mount()
        assertEquals(!saving, screen.page().items.single { it.id == "nav:library" }.enabled)
    }

    private fun mount() {
        val item = screen.page().items.single { it.kind == "blob" }
        blob.mount(layer, item, 0, 0, 400, 200, false) { id, value ->
            actions += id
            screen.action(id, value)
            mount()
        }
        child.setWillNotDraw(true)
        child.onSeek = { moves += it }
        val exact = View.MeasureSpec.EXACTLY
        host.measure(View.MeasureSpec.makeMeasureSpec(500, exact), View.MeasureSpec.makeMeasureSpec(900, exact))
        host.layout(0, 0, 500, 900)
    }

    private fun select(slot: String) {
        screen.action("home.select.$slot", "")
        mount()
        assertSelected(slot)
    }

    private fun assertSelected(slot: String) {
        val page = screen.page()
        assertEquals("home.select.$slot", page.items.single { it.kind == "choice" && it.checked }.id)
        val capture = page.items.single { it.kind == "blob" }
        assertEquals("home.capture.$slot", capture.id)
        assertEquals(capture.enabled, child.isClickable)
        assertEquals(listOf(capture.label, capture.value).filter(String::isNotBlank).joinToString(", "),
            child.contentDescription.toString())
        assertFalse(host.moving)
    }

    private fun scenarios(run: () -> Unit) {
        val previous = ValueAnimator.getDurationScale()
        val setter = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            for (scale in listOf(0f, 1f)) for (slot in listOf("one", "loop")) {
                setter.invoke(null, scale)
                source = slot
                publish(false)
                select(source)
                actions.clear()
                moves.clear()
                run()
            }
        } finally { setter.invoke(null, previous) }
    }

    private fun down() { assertTrue(touch.one(MotionEvent.ACTION_DOWN, 200f, 100f)); assertTrue(child.isPressed) }
    private fun drag() {
        down()
        touch.one(MotionEvent.ACTION_MOVE, endX, 100f)
        assertEquals(endX / 400f, moves.last(), 0f)
        assertFalse(child.isPressed)
        assertFalse(host.moving)
    }
    private fun up() { touch.one(MotionEvent.ACTION_UP, endX, 100f) }
    private fun reattach() {
        val same = child
        host.content.removeView(layer)
        assertFalse(same.mounted)
        host.content.addView(layer, FrameLayout.LayoutParams(400, 200))
        mount()
        assertSame(same, child)
        assertTrue(child.mounted)
    }
    private fun assertNoRelease() {
        assertTrue(actions.toString(), actions.isEmpty())
        assertFalse(child.isPressed)
        assertSelected(source)
    }
    private fun assertOneRelease() {
        assertEquals(listOf("home.select.$target"), actions)
        assertSelected(target)
    }

    @Test fun savingKeyChangeReturnsActiveDragAndIgnoresItsLateUp() = scenarios {
        drag()
        publish(true)
        up()
        assertNoRelease()
        publish(false)
        drag(); up()
        assertOneRelease()
    }

    @Test fun clearingSavingDoesNotRestartAnAlreadyOwnedReturn() = scenarios {
        drag()
        publish(true)
        val samples = moves.toList()
        publish(false)
        touch.one(MotionEvent.ACTION_MOVE, endX, 100f)
        up()
        assertEquals(samples, moves)
        assertNoRelease()
    }

    @Test fun detachRetiresDragAndReattachSchedulesItsReturn() = scenarios {
        drag()
        reattach()
        up()
        assertNoRelease()
        drag(); up()
        assertOneRelease()
    }

    @Test fun repeatedRetirementDoesNotTakeOverProgrammaticSettling() = scenarios {
        select(target)
        publish(true)
        reattach()
        publish(false)
        assertTrue(actions.isEmpty())
        assertSelected(target)
    }

    @Test fun completedDragKeepsItsAcceptedCommitAcrossSavingAndDetach() = scenarios {
        drag(); up()
        assertOneRelease()
        publish(true)
        reattach()
        publish(false)
        assertOneRelease()
    }

    @Test fun externalSelectionTakeoverKeepsItsOwnTransitionAcrossKeyReset() = scenarios {
        drag()
        select(target)
        publish(true)
        up()
        assertSelected(target)
        assertTrue(actions.isEmpty())
    }

    @Test fun restartBeforeSlopDoesNotCreatePhantomMotion() = scenarios {
        down()
        touch.one(MotionEvent.ACTION_MOVE, 201f, 100f)
        publish(true)
        up()
        assertTrue(moves.isEmpty())
        assertNoRelease()
        publish(false)
        drag(); up()
        assertOneRelease()
    }

    @Test fun closeStyleRetirementClearsGestureWithoutNavigationCommit() = scenarios {
        drag()
        val retired = child
        blob.unmount()
        assertFalse(retired.mounted)
        up()
        mount()
        assertNotSame(retired, child)
        assertNoRelease()
    }
}
