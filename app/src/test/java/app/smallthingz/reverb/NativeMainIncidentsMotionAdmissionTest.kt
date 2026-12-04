package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeMainIncidentsMotionAdmissionTest {
    private class Store(val context: Context) : IncidentHistoryAccess {
        override val revisions = MutableStateFlow(0L)
        val incident = RecordingIncident(occurredAtMillis = 1_700_000_000_000L, pid = 42)
        val deleted = mutableListOf<List<RecordingIncident>>()
        override suspend fun readHistory(zone: ZoneId) =
            prepareIncidentHistory(listOf(incident), zone = zone, resources = context.resources)
        override fun toggleAcknowledgedInBackground(incident: RecordingIncident) = error("unexpected acknowledgement")
        override fun deleteInBackground(incidents: List<RecordingIncident>) { deleted.add(incidents.toList()) }
    }

    private class Fixture : AutoCloseable {
        val host = NativeMotionHostFixture()
        val store = Store(host.activity)
        val screen = NativeIncidentsScreen(object : NativeScreenHost {
            override val activity = host.activity
            override fun navigate(route: String) = host.open(route)
            override fun invalidate() {}
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun launchPicker(code: Int, intent: Intent) = error("unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("unexpected permission")
        }, NativeIncidentHistory(IncidentHistoryController(store), host.activity.lifecycleScope))
        private var target = ""
        private var delivered = 0
        init {
            host.activity.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { if (!screen.back()) host.back() }
            })
            val button = View(host.activity).apply {
                setOnClickListener {
                    delivered++
                    screen.action(target, "")
                }
            }
            host.motion.content.addView(button, FrameLayout.LayoutParams(500, 1000))
            button.layout(0, 0, 500, 1000)
            screen.start()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(screen.page().items.any { it.id == "selection.start" && it.enabled })
        }
        fun tap(id: String, expected: Boolean) {
            target = id
            screen.page()
            val before = delivered
            host.touch.one(MotionEvent.ACTION_DOWN, 200f, 150f)
            host.touch.one(MotionEvent.ACTION_UP, 200f, 150f)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(before + if (expected) 1 else 0, delivered)
        }
        fun blocked() {
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                host.motion.content.importantForAccessibility)
            tap("selection.start", false); tap("clear.all", false)
            assertNull(screen.page().sheet); assertTrue(store.deleted.isEmpty())
        }
        override fun close() { screen.close(); host.close() }
    }

    @Test fun predictiveCancelBlocksEffectsUntilReturnThenRestoresRealDeletionAndConfirmation() = Fixture().use { f ->
        f.host.open("incidents"); f.host.settle()
        f.host.startBack(); f.blocked()
        f.host.motion.progressBack(.65f); f.blocked()
        f.host.motion.cancelBack(); f.host.frame(.4f); f.blocked()
        f.host.settle()
        f.tap("selection.start", true); f.tap("selection.all", true); f.tap("selection.delete", true)
        assertEquals(listOf(listOf(f.store.incident)), f.store.deleted)
        assertTrue(f.screen.previewsRouteBack)
        f.tap("clear.all", true)
        assertNotNull(f.screen.page().sheet)
        assertEquals(1, f.store.deleted.size)
    }

    @Test fun accessibleBackClosesEntryWhileOtherHeaderEffectsStayBlockedDuringExit() = Fixture().use { f ->
        f.host.open("incidents"); f.host.frame(.4f); f.blocked()
        val node = f.host.motion.createAccessibilityNodeInfo()
        assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
        assertTrue(f.host.motion.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals("home", f.host.routes.current); f.blocked()
        f.host.settle(); assertFalse(f.host.motion.moving)
        f.host.open("incidents"); f.host.settle(); f.tap("selection.start", true)
        assertFalse(f.screen.previewsRouteBack)
        f.host.activity.onBackPressedDispatcher.onBackPressed()
        assertEquals("incidents", f.host.routes.current); assertTrue(f.screen.previewsRouteBack)
        assertTrue(f.store.deleted.isEmpty())
    }
}
