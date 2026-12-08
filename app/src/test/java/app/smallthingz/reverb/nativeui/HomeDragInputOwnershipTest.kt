package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.reverb.R
import app.smallthingz.reverb.reverbButtonPresentation
import app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob

import android.os.SystemClock
import android.provider.Settings
import android.app.Application
import android.graphics.Picture
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.reverb.HomeClearServiceShadow
import app.smallthingz.reverb.HomeRecorderFixture
import app.smallthingz.reverb.NativeMotionEvents
import app.smallthingz.reverb.NativePage
import app.smallthingz.reverb.admitsNativeHomePull
import app.smallthingz.reverb.RetentionMode
import app.smallthingz.reverb.ReverbService.BufferSlot
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi", shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
@LooperMode(LooperMode.Mode.PAUSED)
class HomeDragInputOwnershipTest : HomeRecorderFixture() {
    private val host = NativeScreenMotion(
        activity, R.drawable.reverb_icon_arrow_back, R.drawable.reverb_icon_warning, R.string.back,
    ) { reverbButtonPresentation }
    private val layer = FrameLayout(activity)
    private var presented: NativePage? = null
    private val touch = NativeMotionEvents(host::dispatchTouchEvent)
    private val child get() = layer.getChildAt(0) as NativeMeasuredBlob
    private val actions = mutableListOf<String>()
    private val commits = mutableListOf<BufferSlot>()
    private data class Delivery(val offer: BufferSlot, val saving: Boolean, val rendered: BufferSlot,
                                val selectedBefore: String, val selectedAfter: String)
    private val deliveries = mutableListOf<Delivery>()
    private val moves = mutableListOf<Float>()
    private lateinit var service: HomeClearServiceShadow
    private var reads = 0
    private lateinit var source: String
    private val target get() = if (source == "one") "loop" else "one"
    private val endX get() = if (source == "one") 50f else 350f

    @Before fun mountWindow() {
        host.admitsHomeOrigin = { host.hasWindowFocus() && admitsNativeHomePull("home", presented) }
        host.admitsHome = { _, _ -> host.admitsHomeOrigin() }
        host.trackingHomeSwipe = { blob.trackingHomeSwipe }
        host.preview = { Picture() }
        host.navigate = { error("Blob stream opened parent panel $it") }
        host.content.addView(layer, FrameLayout.LayoutParams(400, 200))
        activity.setContentView(host)
        val recorder = recorder()
        connect(recorder)
        service = Shadow.extract(recorder)
        val deliver = checkNotNull(blob.onBufferSelectionCommitted)
        blob.onBufferSelectionCommitted = { slot ->
            val before = checkedChoice()
            val rendered = blob.renderedBuffer
            commits += slot
            deliver(slot)
            deliveries += Delivery(slot, !before.enabled, rendered, before.id, checkedChoice().id)
        }
        onInvalidated = { mount() }
        publish(false)
    }

    @After fun releaseWindow() {
        onInvalidated = {}
        blob.unmount()
    }

    private fun checkedChoice() = screen.page().items.single { it.kind == "choice" && it.checked }

    private fun ensureStateRead() {
        if (reads < service.reads.size) return
        // Dispatch Home's scheduled Runnable now. Its normal admission, getState callback
        // and scheduling of the next periodic poll all run without a display-clock tick.
        val now = SystemClock.uptimeMillis()
        ReflectionHelpers.getField<Runnable>(screen, "poll").run()
        assertEquals("Periodic read advanced the display clock", now, SystemClock.uptimeMillis())
        assertEquals("Expected one new periodic recorder request", reads + 1, service.reads.size)
    }

    private fun publish(saving: Boolean, active: BufferSlot? = null) {
        ensureStateRead()
        while (reads < service.reads.size) service.reads[reads++].state(
            1, active != null, active, 0f, 0L, 0f, 0L, true, false, true, RetentionMode.TIME, saving)
        mount()
        assertEquals(!saving, screen.page().items.single { it.id == "nav:library" }.enabled)
    }

    private fun mount() {
        val page = screen.page()
        presented = page
        val item = page.items.single { it.kind == "blob" }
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
        settle()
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
        val resolver = activity.contentResolver
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        val previous = Settings.Global.getString(resolver, key)
        try {
            for (scale in listOf(0f, 1f)) for (slot in listOf("one", "loop")) {
                Settings.Global.putFloat(resolver, key, scale)
                source = slot
                publish(false)
                select(source)
                actions.clear()
                moves.clear()
                commits.clear()
                deliveries.clear()
                // Hold a real outstanding poll so changing the saving key after UP
                // cannot accidentally run the entire animation before publication.
                ensureStateRead()
                run()
            }
        } finally { Settings.Global.putString(resolver, key, previous) }
    }

    private fun settle() = main.idleFor(400, MILLISECONDS)
    private val targetSlot get() = if (target == "one") BufferSlot.ONE_SHOT else BufferSlot.LOOPING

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
        settle()
        assertTrue(commits.toString(), commits.isEmpty())
        assertTrue(actions.toString(), actions.isEmpty())
        assertFalse(child.isPressed)
        assertSelected(source)
    }
    private fun clearSavingBeforeTerminal() {
        ensureStateRead()
        assertTrue("Unexpected terminal before clearing saving: $deliveries", commits.isEmpty())
        assertFalse("Home must still be saving before the state callback", checkedChoice().enabled)
        publish(false)
    }

    private fun assertDelivery(saving: Boolean, chosen: String) {
        assertEquals(listOf(Delivery(targetSlot, saving, targetSlot, "home.select.$source",
            "home.select.$chosen")), deliveries)
    }

    private fun assertOneRelease() {
        settle()
        assertEquals(listOf(targetSlot), commits)
        assertTrue(actions.toString(), actions.isEmpty())
        assertDelivery(saving = false, chosen = target)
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
        screen.action("home.select.$target", "")
        publish(true)
        reattach()
        clearSavingBeforeTerminal()
        assertOneRelease()
    }

    @Test fun completedDragKeepsItsAcceptedCommitAcrossSavingAndDetach() = scenarios {
        drag(); up()
        assertTrue(commits.isEmpty())
        publish(true)
        reattach()
        clearSavingBeforeTerminal()
        assertOneRelease()
    }

    @Test fun savingAtTerminalRejectsReleasedSelectionAndRestoresTheMountedFace() = scenarios {
        drag()
        up()
        assertTrue(commits.isEmpty())
        publish(true)
        settle()
        assertEquals(listOf(targetSlot), commits)
        assertDelivery(saving = true, chosen = source)
        assertSelected(source)
        publish(false)
        settle()
        assertSelected(source)
        assertEquals(listOf(targetSlot), commits)
        assertTrue(actions.isEmpty())
    }

    @Test fun externalSelectionTakeoverKeepsItsOwnTransitionAcrossKeyReset() = scenarios {
        drag()
        publish(true, active = targetSlot)
        up()
        settle()
        assertTrue(commits.isEmpty())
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
