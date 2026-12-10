package app.smallthingz.reverb

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.lifecycle.lifecycleScope
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** The route owns its screen; the Activity owns the upstream history and window motion. */
internal class NativeIncidentsOwnerFixture(
    val store: Store = Store(),
    controller: IncidentHistoryController = IncidentHistoryController(store, displayTimeZone = { ZoneOffset.UTC }),
) : AutoCloseable {
    val window = NativeMotionHostFixture()
    val history = NativeIncidentHistory(controller, window.activity.lifecycleScope)
    private var mounted: NativeIncidentsScreen? = null
    val screen get() = checkNotNull(mounted)
    var invalidations = 0
    var measured: IntArray? = null
    val placements = mutableListOf<Pair<Int, Int>>()
    var boundRows = emptyList<String>()
    private var closed = false

    class Store : IncidentHistoryAccess {
        override val revisions = MutableStateFlow(0L)
        var records = listOf(RecordingIncident(10_000L))
        var pending: CompletableDeferred<Unit>? = null
        var activeReads = 0
        var reads = 0
        val deletions = mutableListOf<List<RecordingIncident>>()
        override suspend fun readHistory(zone: ZoneId): IncidentHistoryPresentation {
            reads++
            activeReads++
            try {
                pending?.await()
                return prepareIncidentHistory(records, zone = zone)
            } finally {
                activeReads--
            }
        }
        override fun toggleAcknowledgedInBackground(incident: RecordingIncident) = error("Unexpected acknowledgement")
        override fun deleteInBackground(incidents: List<RecordingIncident>) { deletions.add(incidents.toList()) }
    }

    private val host = object : NativeScreenHost {
        override val activity = window.activity
        override val isCurrentRoute get() = window.routes.current == "incidents"
        override fun invalidate() { invalidations++ }
        override fun viewportPosition(rows: List<String>) = measured?.takeIf { rows == boundRows && isCurrentRoute }
        override fun restoreViewport(rows: List<String>, index: Int, offset: Int) {
            boundRows = rows.toList()
            placements.add(index to offset)
            measured = null
        }
        override fun navigate(route: String) = error("Unexpected screen navigation")
        override fun previewTheme(mode: AppThemeMode?) {}
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
    }

    fun open(saved: Bundle? = null, sampleEntry: Boolean = false) {
        check(!closed && mounted == null)
        if (sampleEntry && !window.motion.moving) {
            // Home already observes the activity history. Deliver that read and the initial
            // decor traversal before starting the animation whose frames the test owns.
            history.states
            idle()
        }
        window.open("incidents")
        mounted = NativeIncidentsScreen(host, history)
        saved?.let(screen::restoreState)
        screen.start()
        if (!sampleEntry) idle()
        screen.page()
    }

    fun publish(records: List<RecordingIncident>) {
        store.records = records
        store.revisions.value++
        idle()
        mounted?.page()
    }

    fun tap(id: String) {
        val page = screen.page()
        assertTrue(id, (page.sheet?.actions ?: page.items).any { it.id == id && it.enabled })
        screen.action(id, "")
    }

    fun leave() {
        check(!screen.back()) { "A screen-local Back must be handled before popping the route" }
        window.back()
        mounted?.close()
        mounted = null
    }

    fun commitBack() {
        val outgoing = screen
        check(!outgoing.back())
        check(window.commitBack {
            check(mounted === outgoing)
            outgoing.close()
            mounted = null
        })
    }

    fun idle() = shadowOf(Looper.getMainLooper()).idle()

    override fun close() {
        if (closed) return
        closed = true
        mounted?.close()
        mounted = null
        window.close()
        idle()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeIncidentsScreenOwnerTest {
    @Test fun closeDuringEntryAndReopenDuringExitPreserveTheDeliveredPose() = NativeIncidentsOwnerFixture().use { f ->
        val motion = f.window
        f.open(sampleEntry = true)
        motion.frame(.5f)
        val opening = motion.pose
        assertTrue(opening > 0f && opening < 1f)
        f.leave()
        assertEquals(opening, motion.pose, .0001f)
        motion.frame(.4f)
        val closing = motion.pose
        assertTrue(closing > 0f && closing < opening)
        f.open(sampleEntry = true)
        assertEquals(closing, motion.pose, .0001f)
        motion.settle()
        assertEquals("incidents", motion.routes.current)
        assertEquals(1f, motion.pose, .0001f)
        assertFalse(motion.motion.moving)
        assertNull(motion.animator)
        f.leave()
        motion.settle()
        assertEquals("home", motion.routes.current)
        assertEquals(0f, motion.pose, .0001f)
        assertEquals(1, f.store.revisions.subscriptionCount.value)
    }

    @Test fun cancelledBackDuringEntryAndInterruptedReturnUseTheDeliveredPose() = NativeIncidentsOwnerFixture().use { f ->
        val host = f.window
        f.open(sampleEntry = true)
        assertTrue(f.screen.previewsRouteBack)
        host.frame(.6f)
        val opening = host.pose
        val entering = checkNotNull(host.animator)
        host.startBack()
        assertEquals(opening, host.pose, .0001f)
        host.motion.progressBack(.6f)
        val dragged = host.pose
        assertEquals(opening * .4f, dragged, .0001f)
        assertFalse(entering.isRunning)
        assertNull(host.animator)
        host.motion.cancelBack()
        assertEquals(dragged, host.pose, .0001f)
        host.frame(.25f)
        val returning = host.pose
        assertTrue(returning > dragged && returning < 1f)
        host.startBack()
        assertEquals(returning, host.pose, .0001f)
        host.motion.progressBack(.5f)
        assertEquals(returning * .5f, host.pose, .0001f)
        assertNull(host.animator)
        host.motion.cancelBack()
        host.settle()
        assertEquals("incidents", host.routes.current)
        assertFalse(host.motion.moving)
        assertEquals(1, host.navigationCount)
        assertTrue(f.store.deletions.isEmpty())
    }

    @Test fun committedBackDeliversOneTerminalExitAndAllowsReopening() = NativeIncidentsOwnerFixture().use { f ->
        val host = f.window
        f.open()
        host.settle()
        host.startBack()
        host.motion.progressBack(.4f)
        val outgoing = f.screen
        f.commitBack()
        assertTrue(host.motion.closingToHome)
        assertEquals(listOf("home", "incidents"), host.routes.snapshot())
        val exit = checkNotNull(host.animator)
        host.motion.presented() // A repeat render during the accepted exit cannot restart it.
        assertSame(exit, host.animator)
        host.frame(.5f)
        assertSame(outgoing, f.screen)
        assertEquals("incidents", host.routes.current)
        host.settle()
        assertEquals(listOf("home"), host.routes.snapshot())
        assertFalse(host.motion.moving)
        assertNull(host.animator)
        f.open()
        host.settle()
        assertEquals(listOf("home", "incidents"), host.routes.snapshot())
        assertTrue(f.screen.previewsRouteBack)
    }

    @Test fun destructionCancelsPendingReadReturnAnimationAndLateScreenEffects() = NativeIncidentsOwnerFixture().use { f ->
        f.open()
        f.window.settle()
        f.tap("clear.all")
        val stale = f.screen
        val delete = requireNotNull(stale.page().sheet).actions.single { it.id == "confirm.delete" }
        val pending = CompletableDeferred<Unit>()
        f.store.pending = pending
        f.publish(f.store.records)
        assertEquals(1, f.store.activeReads)
        assertFalse(requireNotNull(stale.page().sheet).admits(delete.id))
        f.tap("cancel")
        assertNull(stale.page().sheet)
        assertTrue(stale.previewsRouteBack)
        f.window.startBack()
        f.window.motion.progressBack(.7f)
        f.window.motion.cancelBack()
        val returning = checkNotNull(f.window.animator)
        f.close()
        val updates = f.invalidations
        val reads = f.store.reads
        assertFalse(returning.isRunning)
        assertNull(f.window.animator)
        assertEquals(0, f.store.activeReads)
        assertEquals(0, f.store.revisions.subscriptionCount.value)
        pending.complete(Unit)
        f.store.revisions.value++
        stale.action(delete.id, "")
        f.idle()
        assertEquals(updates, f.invalidations)
        assertEquals(reads, f.store.reads)
        assertTrue(f.store.deletions.isEmpty())
        NativeIncidentsOwnerFixture(f.store, f.history.controller).use { next ->
            next.open()
            assertEquals(1, f.store.revisions.subscriptionCount.value)
            assertTrue(next.screen.page().items.any { it.id.startsWith("row.") })
        }
        assertEquals(0, f.store.revisions.subscriptionCount.value)
    }

    @Test fun retiredScreenCannotDisconnectReplacementOrDeleteNewArrivals() = NativeIncidentsOwnerFixture().use { f ->
        val selected = RecordingIncident(10_000L)
        val anotherDay = RecordingIncident(90_000_000L)
        f.store.records = listOf(selected, anotherDay)
        f.open()
        f.window.settle()
        val retired = f.screen
        f.tap("filter.day")
        f.tap("filter.day.0")
        f.tap("clear.all")
        assertTrue(requireNotNull(retired.page().sheet).admits("confirm.delete"))
        val saved = retired.saveState()
        assertTrue(retired.back()) // Dismiss the sheet.
        assertTrue(retired.back()) // Leave the date filter.
        f.leave()
        f.window.settle()
        f.open(saved)
        val replacement = f.screen
        assertNull(replacement.page().sheet)
        retired.close()
        retired.action("confirm.delete", "")
        assertNotSame(retired, replacement)
        assertTrue(f.store.deletions.isEmpty())
        assertEquals(1, f.store.revisions.subscriptionCount.value)
        val days = replacement.page().items.map { it.id }.filter { it.startsWith("day.") }
        assertEquals(listOf("day.0"), days)
        f.tap("selection.start")
        f.tap("selection.all")
        f.tap("selection.delete")
        assertEquals(listOf(listOf(selected)), f.store.deletions)
        f.tap("clear.all")
        val newcomer = RecordingIncident(130_000_000L)
        f.publish(f.store.records + newcomer)
        replacement.action("confirm.delete", "")
        assertEquals(setOf(selected, anotherDay), f.store.deletions.last().toSet())
        assertFalse(f.store.deletions.flatten().contains(newcomer))
    }
}
