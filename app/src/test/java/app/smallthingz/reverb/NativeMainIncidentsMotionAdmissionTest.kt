package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.animation.ValueAnimator
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import java.time.Duration
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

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
        private val childTouches = mutableListOf<Int>()
        private val delivered = mutableListOf<String>()
        init {
            host.activity.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { if (!screen.back()) check(host.commitBack()) }
            })
            val button = View(host.activity).apply {
                setOnTouchListener { _, event ->
                    childTouches.add(event.actionMasked)
                    false
                }
                setOnClickListener {
                    delivered.add(target)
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
            assertTrue("Expected enabled action $id", screen.page().items.any { it.id == id && it.enabled })
            val touchStart = childTouches.size
            val clickStart = delivered.size
            host.touch.one(MotionEvent.ACTION_DOWN, 200f, 150f)
            host.touch.one(MotionEvent.ACTION_UP, 200f, 150f)
            val stream = if (expected) listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP) else emptyList()
            assertEquals("Child touch stream for $id", stream, childTouches.drop(touchStart))
            // A settled child can post View.performClick. A blocked child got no input;
            // draining the looper here would also advance the animator between header probes.
            if (expected) shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Screen callback for $id", if (expected) listOf(id) else emptyList(), delivered.drop(clickStart))
        }
        fun blocked() {
            val animator = host.animator
            val pose = host.pose
            assertTrue(host.motion.moving)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                host.motion.content.importantForAccessibility)
            tap("selection.start", false)
            tap("clear.all", false)
            assertSame(animator, host.animator)
            assertEquals(pose, host.pose, 0f)
            assertTrue(host.motion.moving)
            assertTrue(screen.previewsRouteBack)
            assertNull(screen.page().sheet)
            assertTrue(store.deleted.isEmpty())
        }
        override fun close() { screen.close(); host.close() }
    }

    @Test fun predictiveCancelBlocksEffectsUntilReturnThenRestoresRealDeletionAndConfirmation() = Fixture().use { f ->
        f.host.open("incidents"); f.host.settle()
        f.host.startBack(); f.blocked()
        f.host.motion.progressBack(.65f); f.blocked()
        val released = f.host.pose
        f.host.motion.cancelBack()
        assertEquals(released, f.host.pose, .0001f)
        f.host.frame(.4f)
        assertTrue(f.host.pose > released && f.host.pose < 1f)
        f.blocked()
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
        val opening = f.host.pose
        assertTrue(f.host.motion.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(opening, f.host.pose, .0001f)
        assertEquals("incidents", f.host.routes.current); f.blocked()
        f.host.settle(); assertFalse(f.host.motion.moving)
        assertEquals("home", f.host.routes.current)
        f.host.open("incidents"); f.host.settle(); f.tap("selection.start", true)
        assertFalse(f.screen.previewsRouteBack)
        f.host.activity.onBackPressedDispatcher.onBackPressed()
        assertEquals("incidents", f.host.routes.current); assertTrue(f.screen.previewsRouteBack)
        assertTrue(f.store.deleted.isEmpty())
    }

    /** Only history storage is substituted. Main's renderer, motion guard and dispatcher handle every click. */
    private class Mounted(val activity: MainActivity, val store: Store) {
        val motion: NativeScreenMotion = ReflectionHelpers.getField(activity, "motion")
        val routes: NativeRouteStack = ReflectionHelpers.getField(activity, "routes")
        private val owners: Map<String, NativeScreen<NativePage>> = ReflectionHelpers.getField(activity, "owners")
        val screen get() = owners.getValue("incidents") as NativeIncidentsScreen
        val pose: Float get() = ReflectionHelpers.getField(motion, "pose")
        val animator: ValueAnimator? get() = ReflectionHelpers.getField(motion, "animator")
        private val main = shadowOf(Looper.getMainLooper())
        private val select get() = motion.content.findViewWithTag<Button>("selection.start")

        fun await(description: String, ready: () -> Boolean) {
            repeat(90) {
                if (ready()) return
                main.idleFor(Duration.ofMillis(16))
            }
            assertTrue("$description (route=${routes.current}, moving=${motion.moving}, pose=$pose, " +
                "attached=${motion.isAttachedToWindow}, focused=${motion.hasWindowFocus()}, " +
                "size=${motion.width}x${motion.height}, animator=$animator, scale=${ValueAnimator.getDurationScale()})", ready())
        }

        private fun performClick(view: View) {
            assertTrue("Attached and measured action: $view", view.isAttachedToWindow && view.width > 0 && view.height > 0)
            val node = view.createAccessibilityNodeInfo()
            try {
                assertTrue(node.isEnabled)
                assertTrue(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK in node.actionList)
            } finally {
                @Suppress("DEPRECATION")
                node.recycle()
            }
            assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }

        fun click(view: View) {
            performClick(view)
            main.idle()
        }

        fun open() {
            await("Home Incidents action") {
                activity.nativeScreenRoute() == "home" &&
                    motion.content.findViewWithTag<Button>("nav:incidents")?.isLaidOut == true
            }
            performClick(requireNotNull(motion.content.findViewWithTag<Button>("nav:incidents")))
            await("Incidents entry animator") { routes.current == "incidents" && motion.moving && animator != null }
            val entry = requireNotNull(animator)
            hold(.4f)
            val held = pose
            await("Hydrated Select and Clear buttons on the moving panel") {
                select?.let { it.isLaidOut && it.isEnabled } == true &&
                    sibling(R.string.incidents_clear_all)?.let { it.isLaidOut && it.isEnabled } == true
            }
            assertSame("Incidents entry must still own the hydrated header", entry, animator)
            assertEquals(held, pose, 0f)
        }

        fun hold(fraction: Float) = requireNotNull(animator).run {
            pause()
            setCurrentFraction(fraction)
        }

        fun settle(endpoint: Float) {
            requireNotNull(animator).end()
            assertFalse(motion.moving)
            assertEquals(endpoint, pose, 0f)
        }

        // Clear and Delete have localized labels but no action tags. Resolve only real buttons
        // in the same mounted controls plane as Select (or Select All in selection mode).
        private fun sibling(label: Int): Button? {
            val anchor = select ?: motion.content.findViewWithTag<Button>("selection.all") ?: return null
            val controls = anchor.parent as ViewGroup
            return (0 until controls.childCount).map(controls::getChildAt).filterIsInstance<Button>()
                .singleOrNull { it.text.toString() == activity.getString(label) }
        }

        fun blocked(phase: String) {
            val owner = screen
            val heldAnimator = animator
            val heldPose = pose
            val selectButton = requireNotNull(select)
            val clearButton = requireNotNull(sibling(R.string.incidents_clear_all))
            assertTrue(phase, motion.moving)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, motion.content.importantForAccessibility)
            for (button in listOf(selectButton, clearButton)) {
                click(button)
                assertEquals(phase, "incidents", routes.current)
                assertSame(phase, owner, screen)
                assertTrue("$phase: ${button.text} changed selection or opened Clear", screen.previewsRouteBack)
                assertNull(phase, screen.page().sheet)
                assertFalse(phase, ShadowDialog.getLatestDialog()?.isShowing == true)
                assertTrue(phase, store.deleted.isEmpty())
                assertTrue(phase, motion.moving)
                assertEquals(phase, heldPose, pose, 0f)
                assertSame(phase, heldAnimator, animator)
            }
        }

        fun enterSelection() {
            click(requireNotNull(select))
            await("Settled Select enters selection and mounts Select All") {
                !screen.previewsRouteBack && motion.content.findViewWithTag<Button>("selection.all")?.isLaidOut == true
            }
        }

        fun checkSettledDeleteAndClear() {
            enterSelection()
            click(requireNotNull(motion.content.findViewWithTag<Button>("selection.all")))
            await("Select All enables the mounted Delete button") {
                sibling(R.string.incidents_delete_selected)?.isEnabled == true
            }
            click(requireNotNull(sibling(R.string.incidents_delete_selected)))
            assertEquals(listOf(listOf(store.incident)), store.deleted)
            await("Deletion exits selection and restores Clear") {
                screen.previewsRouteBack && sibling(R.string.incidents_clear_all)?.isLaidOut == true
            }
            click(requireNotNull(sibling(R.string.incidents_clear_all)))
            await("Clear opens its confirmation") {
                val dialog = ShadowDialog.getLatestDialog()
                activity.nativeScreenPage()?.sheet?.destructiveId == "confirm.delete" && dialog?.isShowing == true &&
                    dialog.findViewById<TextView>(R.id.confirm_message)?.text.toString() ==
                    activity.getString(R.string.incidents_clear_all_detail)
            }
            assertEquals("Opening Clear must not delete again", listOf(listOf(store.incident)), store.deleted)
        }
    }

    private fun withMounted(exercise: Mounted.() -> Unit) {
        val prefs = getRecorderPreferences(RuntimeEnvironment.getApplication())
        val onboarding = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val oldScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        try {
            assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            controller.create()
            val activity = controller.get()
            val store = Store(activity)
            val history = ReflectionHelpers.callInstanceMethod<NativeIncidentHistory>(activity, "getIncidentHistory")
            ReflectionHelpers.setField(history.controller, "access", store)
            val mounted = Mounted(activity, store)
            controller.start().resume().visible()
            mounted.await("Attached Main window") { mounted.motion.isAttachedToWindow }
            controller.windowFocusChanged(true)
            mounted.await("Focused and measured Main window") {
                mounted.motion.isAttachedToWindow && mounted.motion.hasWindowFocus() &&
                    mounted.motion.width > 0 && mounted.motion.height > 0
            }
            // Main presents the new route on a frame. Keep its entry animator observable
            // while the mounted Select and Clear controls receive their own layout frames.
            val oldDelay = ShadowChoreographer.getFrameDelay()
            val oldPaused = ShadowChoreographer.isPaused()
            try {
                setScale.invoke(null, 1f)
                ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
                ShadowChoreographer.setPaused(true)
                mounted.exercise()
            } finally {
                ShadowChoreographer.setFrameDelay(oldDelay)
                ShadowChoreographer.setPaused(oldPaused)
            }
        } finally {
            try { controller.close() } finally {
                setScale.invoke(null, oldScale)
                assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, onboarding).commit())
            }
        }
    }

    @Test
    @Config(application = ReverbApplication::class, qualifiers = "w360dp-h640dp-mdpi")
    fun predictiveCancelKeepsHeaderEffectsBlockedThroughReturnAndRestoresDeletion() = withMounted {
        open()
        settle(1f)
        val outgoing = screen
        val dispatcher = activity.onBackPressedDispatcher
        dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT))
        assertEquals(1f, pose, 0f)
        blocked("predictive start at zero displacement")
        dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, .02f, BackEventCompat.EDGE_LEFT))
        val released = pose
        assertTrue(released > 0f && released < 1f)
        blocked("predictive progress")
        dispatcher.dispatchOnBackCancelled()
        assertEquals(released, pose, .0001f)
        hold(.4f)
        assertTrue(pose > released && pose < 1f)
        blocked("return after cancel")
        settle(1f)
        assertSame(outgoing, screen)
        assertTrue(screen.previewsRouteBack)
        checkSettledDeleteAndClear()
    }

    @Test
    @Config(application = ReverbApplication::class, qualifiers = "w360dp-h640dp-mdpi")
    fun entryAndExitBlockHeaderEffectsWhileAccessibleBackCanClose() = withMounted {
        open()
        val opening = pose
        assertTrue(opening > 0f && opening < 1f)
        blocked("entry")
        val back = motion.createAccessibilityNodeInfo()
        try {
            assertTrue(back.isVisibleToUser)
            assertEquals(activity.getString(R.string.back), back.contentDescription.toString())
        } finally {
            @Suppress("DEPRECATION")
            back.recycle()
        }
        click(motion)
        assertTrue(motion.closingToHome)
        assertEquals(opening, pose, .0001f)
        hold(.5f)
        assertTrue(pose > 0f && pose < opening)
        blocked("committed exit")
        settle(0f)
        assertEquals("home", routes.current)
        assertTrue(store.deleted.isEmpty())
        open()
        settle(1f)
        enterSelection()
        click(requireNotNull(motion.content.findViewWithTag<Button>("back")))
        assertEquals("incidents", routes.current)
        assertTrue(screen.previewsRouteBack)
        assertFalse(motion.moving)
        assertTrue(store.deleted.isEmpty())
    }

    @Test
    @Config(application = ReverbApplication::class, qualifiers = "w360dp-h640dp-mdpi")
    fun staleEntryAccessibilityClickCannotRestartExitOrPopASettledReplacement() = withMounted {
        open()
        val shell = motion
        val caller = screen
        fun advertisesBack(): Boolean {
            val node = shell.createAccessibilityNodeInfo()
            return try { AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK in node.actionList }
            finally { node.recycle() }
        }
        assertTrue(shell.isAttachedToWindow && shell.hasWindowFocus())
        assertTrue(advertisesBack())
        assertTrue(shell.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        assertTrue(shell.closingToHome)
        hold(.5f)
        val exit = requireNotNull(animator)
        val released = pose
        assertFalse(advertisesBack())
        // An accessibility client can ask for yesterday's advertised action by ID.
        assertFalse(shell.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        assertSame(exit, animator)
        assertEquals(released, pose, 0f)
        assertSame(caller, screen)
        assertEquals("incidents", routes.current)
        settle(0f)
        assertEquals(listOf("home"), routes.snapshot())

        open()
        assertSame(shell, motion)
        assertTrue(advertisesBack())
        settle(1f)
        assertFalse(advertisesBack())
        assertFalse(shell.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(listOf("home", "incidents"), routes.snapshot())
        enterSelection()
        assertFalse(screen.previewsRouteBack)
        assertTrue(store.deleted.isEmpty())
    }
}
