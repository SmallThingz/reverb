package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeIncidentGestures
import android.app.Application
import android.graphics.PointF
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeIncidentAnchoredMenuTest {
    @Test fun rowCommandCannotBypassTheMenuAndBackgroundCannotChangeItsTarget() =
        NativeIncidentsOwnerFixture().use { f ->
            f.open()
            val row = f.screen.page().items.single { it.id.startsWith("row.") }
            f.screen.action(row.id, "context.delete")
            f.screen.action("context.delete", "")
            assertTrue(f.store.deletions.isEmpty())

            f.screen.action(row.id, "context.open")
            f.screen.action("context.delete", "") // The menu has not been presented yet.
            val page = f.screen.page()
            val menu = requireNotNull(page.anchoredMenu)
            assertEquals(row.id, menu.anchorId)
            assertEquals(listOf("context.copy", "context.details", "context.delete"), menu.actions.map { it.id })
            assertTrue(menu.actions.all { a -> page.items.none { it.id == a.id } })
            f.screen.action("clear.all", "")
            assertNull(f.screen.page().sheet)
            assertEquals(menu, f.screen.page().anchoredMenu)
            f.screen.action("context.details", "")
            val details = f.screen.page()
            assertNull(details.anchoredMenu)
            assertTrue(details.items.any { it.id.startsWith("detail.") })
            f.screen.action("context.delete", "")
            assertTrue(f.store.deletions.isEmpty())
        }

    @Test fun equalRebindDeletesExactLiveOccurrenceAndReplacementRejectsStaleDelete() =
        NativeIncidentsOwnerFixture().use { f ->
            val target = RecordingIncident(10_000L, pid = 27, processStartedAtMillis = 1)
            val anotherDay = RecordingIncident(90_000_000L)
            f.store.records = listOf(target, anotherDay)
            f.open()
            val rowId = "row." + recordingIncidentPresentationKey(target)
            f.screen.action(rowId, "context.open")
            val menu = requireNotNull(f.screen.page().anchoredMenu)
            val updated = target.copy(acknowledgedAtMillis = 50_000)
            f.publish(listOf(updated, anotherDay))
            assertEquals(menu, f.screen.page().anchoredMenu)
            f.screen.action("context.delete", "")
            assertEquals(listOf(listOf(updated)), f.store.deletions)
            f.screen.page()
            f.screen.action(rowId, "context.open")
            assertEquals(menu, f.screen.page().anchoredMenu)
            val reusedPid = target.copy(processStartedAtMillis = 2)
            f.publish(listOf(reusedPid, anotherDay))
            assertNull(f.screen.page().anchoredMenu)
            f.screen.action("context.delete", "")
            assertEquals(listOf(listOf(updated)), f.store.deletions)
        }

    @Test fun detailActionsRecheckTheLiveOccurrenceBeforeTheNextPresentation() =
        NativeIncidentsOwnerFixture().use { f ->
            val target = RecordingIncident(10_000L, pid = 27, processStartedAtMillis = 1)
            val anotherDay = RecordingIncident(90_000_000L)
            f.store.records = listOf(target, anotherDay)
            f.open()
            val key = recordingIncidentPresentationKey(target)
            val rowId = "row.$key"
            f.screen.action(rowId, "context.open")
            f.screen.page()
            f.screen.action("context.details", "")
            assertTrue(f.screen.page().items.any { it.id == "delete.$key" && it.enabled })

            // Publish to the controller, keeping the previously mounted controls for this turn.
            val enriched = target.copy(resumedAtMillis = 12_000L)
            f.store.records = listOf(enriched, anotherDay)
            f.store.revisions.value++
            f.idle()
            f.screen.action("delete.$key", "")
            assertEquals(listOf(listOf(enriched)), f.store.deletions)

            val replacement = enriched.copy(processStartedAtMillis = 2)
            f.store.records = listOf(replacement, anotherDay)
            f.store.revisions.value++
            f.idle()
            assertTrue(f.history.controller.state.history.rows.any { it.incident == replacement })
            f.screen.action("delete.$key", "")
            f.screen.action(rowId, "true") // The store fixture rejects any acknowledgement.
            assertEquals(listOf(listOf(enriched)), f.store.deletions)
            assertFalse(f.screen.page().items.any { it.id == "delete.$key" })
        }

    @Test fun heldHistoryDisablesMutationButDismissDoesNotRequireMutationAdmission() =
        NativeIncidentsOwnerFixture().use { f ->
            f.open()
            val row = f.screen.page().items.single { it.id.startsWith("row.") }
            f.screen.action(row.id, "context.open")
            val menu = requireNotNull(f.screen.page().anchoredMenu)
            assertTrue(menu.actions.single { it.id == "context.delete" }.enabled)
            f.store.pending = CompletableDeferred<Unit>()
            f.publish(f.store.records)
            val held = requireNotNull(f.screen.page().anchoredMenu)
            assertTrue(held.actions.single { it.id == "context.copy" }.enabled)
            assertFalse(held.actions.single { it.id == "context.delete" }.enabled)
            f.screen.action("context.delete", "")
            assertTrue(f.store.deletions.isEmpty())
            f.screen.action(requireNotNull(held.dismissId), "")
            assertNull(f.screen.page().anchoredMenu)
        }

    @Test fun gestureSuppliesLocalTouchOrKeyboardAnchorBeforeOpeningAndGroupSelectsDirectly() =
        NativeIncidentsOwnerFixture().use { f ->
            f.open()
            val page = f.screen.page()
            val group = page.items.single { it.id.startsWith("group.") }
            val row = page.items.single { it.id.startsWith("row.") }
            val activity = f.window.activity
            val root = FrameLayout(activity)
            val heading = TextView(activity)
            val occurrence = TextView(activity)
            root.addView(heading)
            root.addView(occurrence)
            f.window.motion.content.addView(root)
            val events = mutableListOf<String>()
            val origins = mutableListOf<PointF?>()
            fun bind(item: NativeItem) = NativeIncidentGestures.bind(root, listOf(group, item), selecting = false, onMenuAnchor = { anchor, id, point ->
                assertSame(occurrence, anchor)
                assertEquals(item.id, id)
                origins.add(point)
                events.add("anchor")
            }) { id, action ->
                events.add(action)
                f.screen.action(id, action)
            }
            bind(row)
            val down = SystemClock.uptimeMillis()
            fun touch(action: Int, x: Float, y: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                try { occurrence.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN, 9f, 11f)
            touch(MotionEvent.ACTION_MOVE, 10f, 13f)
            bind(row.copy(label = "Updated"))
            assertTrue(occurrence.performLongClick())
            assertEquals(PointF(10f, 13f), origins.single())
            touch(MotionEvent.ACTION_CANCEL, 10f, 13f)
            assertTrue(f.screen.back())
            f.screen.page()
            assertTrue(occurrence.performLongClick())
            assertNull(origins.last())
            assertTrue(f.screen.back())
            f.screen.page()
            assertTrue(heading.performLongClick())
            assertEquals(listOf("anchor", "context.open", "anchor", "context.open", "context.select"), events)
            assertTrue(f.screen.page().items.single { it.id == row.id }.checked)
            assertNull(f.screen.page().anchoredMenu)

            touch(MotionEvent.ACTION_DOWN, 6f, 7f)
            bind(row.copy(id = "row.replacement"))
            val priorCount = events.size
            occurrence.performLongClick()
            assertEquals(priorCount, events.size)
            touch(MotionEvent.ACTION_CANCEL, 6f, 7f)
            NativeIncidentGestures.clear(root)
            assertFalse(occurrence.isLongClickable)
            assertFalse(heading.isLongClickable)
        }

    @Test fun rowAnchorIsACopyAndMultitouchBlocksEqualRebindUntilUp() =
        NativeIncidentsOwnerFixture().use { f ->
            f.open()
            val row = f.screen.page().items.single { it.id.startsWith("row.") }
            val root = FrameLayout(f.window.activity)
            val view = TextView(f.window.activity)
            root.addView(view)
            f.window.motion.content.addView(root)
            val calls = mutableListOf<String>()
            val origins = mutableListOf<PointF?>()
            fun bind(item: NativeItem) = NativeIncidentGestures.bind(root, listOf(item), selecting = false, onMenuAnchor = { v, id, p ->
                assertSame(view, v)
                assertEquals(row.id, id)
                calls += "anchor"
                origins.add(p)
            }) { id, action ->
                assertEquals(row.id, id)
                calls += action
                f.screen.action(id, action)
            }
            val down = SystemClock.uptimeMillis()
            fun touch(action: Int, t: Long, x: Float, y: Float, second: Boolean = false) {
                val count = if (second) 2 else 1
                val props = Array(count) { i -> MotionEvent.PointerProperties().apply {
                    id = if (i == 0) 7 else 2
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                } }
                val points = Array(count) { i -> MotionEvent.PointerCoords().apply {
                    this.x = x + 3 * i; this.y = y + 5 * i; pressure = 1f
                } }
                val event = MotionEvent.obtain(down, down + t, action, count, props, points,
                    0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { view.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            fun openAndDismiss() {
                assertTrue(view.performLongClick())
                assertEquals(row.id, f.screen.page().anchoredMenu?.anchorId)
                assertTrue(f.screen.back())
                assertNull(f.screen.page().anchoredMenu)
            }
            try {
                bind(row)
                touch(MotionEvent.ACTION_DOWN, 0, 9f, 11f)
                openAndDismiss()
                val first = requireNotNull(origins.single())
                assertEquals(PointF(9f, 11f), first)
                first.set(70f, 80f) // The consumer owns this copy, not the live contact.
                openAndDismiss()
                val second = requireNotNull(origins[1])
                assertEquals(PointF(9f, 11f), second)
                touch(MotionEvent.ACTION_MOVE, 1, 10f, 13f)
                assertEquals(PointF(70f, 80f), first)
                assertEquals(PointF(9f, 11f), second)
                openAndDismiss()
                assertEquals(PointF(10f, 13f), origins[2])
                val secondIndex = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
                touch(MotionEvent.ACTION_POINTER_DOWN or secondIndex, 2, 10f, 13f, true)
                bind(row.copy(label = "Updated"))
                assertTrue(view.isAttachedToWindow && view.isLongClickable)
                view.performLongClick()
                touch(MotionEvent.ACTION_POINTER_UP or secondIndex, 3, 10f, 13f, true)
                view.performLongClick()
                assertNull(f.screen.page().anchoredMenu)
                assertEquals(3, origins.size)
                touch(MotionEvent.ACTION_UP, 4, 10f, 13f)
                openAndDismiss() // Non-touch long click on the same holder after the terminal event.
                assertEquals(4, origins.size)
                assertNull(origins.last())
                assertEquals(listOf("anchor", "context.open", "anchor", "context.open",
                    "anchor", "context.open", "anchor", "context.open"), calls)
            } finally { NativeIncidentGestures.clear(root) }
        }
}
