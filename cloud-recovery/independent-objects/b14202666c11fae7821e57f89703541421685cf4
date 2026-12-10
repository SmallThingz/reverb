package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.reverb.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class NativeLibraryPredictiveToolbarMembershipTest {
    private class Fixture(val activity: MainActivity) {
        private fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        val root = field("root").get(activity) as FrameLayout
        val window = field("renderer").get(activity) as NativeReverbWindow
        val row = placementRecord(0)
        val save = PendingSave(UUID.randomUUID().toString(), "Toolbar save", 1L, 2000L, SavePhase.SAVING, 0f)
        val screen: NativeLibraryScreen
        val back get() = activity.onBackPressedDispatcher

        init {
            @Suppress("UNCHECKED_CAST")
            val owners = field("owners").get(activity) as MutableMap<String, NativeScreen>
            val routes = field("routes").get(activity) as NativeRouteStack
            owners[routes.current]?.stop()
            field("routes").set(activity, NativeRouteStack(false, listOf("home", "library")))
            // Use the Activity's owner factory so the Android dispatcher has its normal callbacks.
            screen = MainActivity::class.java.getDeclaredMethod("owner", String::class.java)
                .apply { isAccessible = true }.invoke(activity, "library") as NativeLibraryScreen
            val catalog: suspend (Context) -> List<RecordingEntity> = { listOf(row) }
            for (source in listOf("knownRecordings", "refreshRecordings")) {
                NativeLibraryScreen::class.java.getDeclaredField(source)
                    .apply { isAccessible = true }.set(screen, catalog)
            }
            DurableSaveJobs.publish(save)
            screen.start()
            publish()
        }

        fun publish(): NativePage = screen.page().also {
            window.present("library", it)
            field("presented").set(activity, it)
        }
        fun tag(id: String): View? = root.findViewWithTag(id)
        fun pendingProgressPacket(): Boolean = NativeReverbWindow::class.java.getDeclaredField("progressPacketPending")
            .apply { isAccessible = true }.getBoolean(window)

        fun toolbarArt(): Bitmap {
            val art = checkNotNull(tag("nav:settings")?.foreground)
            val bounds = Rect(art.bounds)
            val image = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            try {
                art.setBounds(0, 0, image.width, image.height)
                art.draw(Canvas(image))
            } finally { art.bounds = bounds }
            return image
        }
        fun progress(fraction: Float, phase: SavePhase = SavePhase.SAVING): NativePage {
            DurableSaveJobs.publish(save.copy(progress = fraction, phase = phase))
            return publish()
        }
        fun selected() {
            val found = arrayListOf<View>()
            root.findViewsWithText(found, row.displayName, View.FIND_VIEWS_WITH_TEXT)
            val button = found.filterIsInstance<Button>().single { it.text.toString().substringBefore('\n') == row.displayName }
            assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            publish()
            assertTrue(button.isSelected)
            assertNotNull(tag("library.selection.clear"))
            assertNull(tag("nav:settings"))
        }
        fun event(progress: Float, edge: Int) = BackEventCompat(0f, 0f, progress, edge)
        fun await(label: String, condition: Fixture.() -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 5000
            do {
                var ready = false
                runOnDeviceMain { ready = condition() }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            fail(label)
        }
    }

    private fun mounted(body: Fixture.() -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var opened: Fixture? = null
            try {
                scenario.onActivity { opened = Fixture(it) }
                val f = checkNotNull(opened)
                f.await("Normal toolbar settled") {
                    activity.hasWindowFocus() && tag("nav:settings")?.let { it.width > 0 && !it.isLayoutRequested } == true
                }
                f.body()
            } finally { scenario.onActivity { opened?.let { f -> DurableSaveJobs.remove(f.save.id) } } }
        }
    }

    @Test fun predictiveMembershipBindsAndRetiresBeforeProgressWithoutRescanningStableFrames() = mounted {
        val left = BackEventCompat.EDGE_LEFT
        val right = BackEventCompat.EDGE_RIGHT
        lateinit var first: View
        lateinit var second: View
        var retirements = 0
        runOnDeviceMain {
            selected()
            back.dispatchOnBackStarted(event(0f, left))
            assertNull(tag("nav:settings"))
            back.dispatchOnBackProgressed(event(.25f, left))
            first = checkNotNull(tag("nav:settings"))
            assertTrue(first.isAttachedToWindow)
            val owner = checkNotNull(screen.currentSelectionBack())
            val clear = checkNotNull(tag("library.selection.clear"))
            val translation = clear.translationX
            assertFalse("Preview cannot dispatch Settings", activity.dispatchNativeAction("nav:settings", ""))
            assertFalse("Preview cannot dispatch Back", activity.dispatchNativeAction("nav:back", ""))
            assertSame(owner, screen.currentSelectionBack())
            assertSame(first, tag("nav:settings"))
            assertEquals(translation, clear.translationX, 0f)
            val semantics = first.createAccessibilityNodeInfo()
            try {
                assertEquals(activity.getString(R.string.open_settings),
                    (semantics.contentDescription ?: semantics.text)?.toString())
            } finally { semantics.recycle() }
            first.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) { retirements++ }
            })
        }
        await("Preview measured") { first.width > 0 && !first.isLayoutRequested }
        runOnDeviceMain {
            val selection = checkNotNull(tag("library.selection.clear"))
            val before = IntArray(2).also(selection::getLocationOnScreen)[0]
            val slots = checkNotNull(screen.page().libraryWindow).slots
            val progress = progress(.2f)
            assertSame(slots, checkNotNull(progress.libraryWindow).slots)
            assertEquals(activity.getString(R.string.save_job_progress, activity.getString(R.string.save_job_materializing), 20),
                progress.items.single { it.id == "save-job:" + save.id }.value)
            assertSame(first, tag("nav:settings"))
            assertFalse(first.isLayoutRequested)
            back.dispatchOnBackProgressed(event(.6f, left))
            assertSame(first, tag("nav:settings"))
            assertEquals(0, retirements)
            // The projection can translate the selection container or its individual controls.
            val location = IntArray(2)
            selection.getLocationOnScreen(location)
            assertTrue("Positive frames moved the existing selection control towards the right",
                location[0] - before > checkNotNull(window.libraryViewport).width / 4)
            back.dispatchOnBackProgressed(event(0f, left))
            assertNull(tag("nav:settings"))
            assertFalse(first.isAttachedToWindow)
            assertEquals(1, retirements)
            back.dispatchOnBackCancelled()
            back.dispatchOnBackStarted(event(0f, right))
            back.dispatchOnBackProgressed(event(.4f, right))
            second = checkNotNull(tag("nav:settings"))
            assertNotSame(first, second)
            back.dispatchOnBackCancelled()
            // Retake before the rollback clock can advance, including when animation scale is zero.
            back.dispatchOnBackStarted(event(.25f, left))
            back.dispatchOnBackProgressed(event(.625f, left))
            assertNotNull(tag("nav:settings"))
            back.dispatchOnBackCancelled()
        }
        await("Cancellation retired preview and kept selection") {
            !second.isAttachedToWindow && tag("nav:settings") == null && tag("library.selection.clear") != null
        }
        runOnDeviceMain {
            back.dispatchOnBackCancelled()
            progress(.4f)
            assertNull(tag("nav:settings"))
            back.onBackPressed()
        }
        await("Ordinary Back committed selection and restored normal toolbar") {
            activity.nativeScreenRoute() == "library" && tag("library.selection.clear") == null &&
                tag("nav:settings")?.isEnabled == true
        }
    }

    @Test fun progressSkipsOnlyToolbarLayoutWhileInputThemeAndPhaseChangesStillBind() = mounted {
        lateinit var normal: View
        lateinit var slots: List<NativeLibrarySlot>
        runOnDeviceMain {
            normal = checkNotNull(tag("nav:settings"))
            slots = checkNotNull(screen.page().libraryWindow).slots
        }
        for (quarter in 1..3) {
            runOnDeviceMain {
                val page = progress(quarter / 4f)
                val pending = page.items.single { it.id == "save-job:" + save.id }
                assertEquals(activity.getString(R.string.save_job_progress, activity.getString(R.string.save_job_materializing),
                    25 * quarter), pending.value)
                assertTrue((tag(pending.id) as TextView).text.contains(pending.value))
                assertSame(slots, checkNotNull(page.libraryWindow).slots)
                assertSame(normal, tag("nav:settings"))
                assertTrue("Percentage deferred the native packet", pendingProgressPacket())
                assertFalse("Percentage requested toolbar layout", normal.isLayoutRequested)
            }
        }
        var startX = 0
        runOnDeviceMain {
            startX = IntArray(2).also(normal::getLocationOnScreen)[0]
            root.layoutParams = root.layoutParams.apply { width = root.width * 3 / 4 }
        }
        await("Toolbar follows changed input width") {
            val node = tag("nav:settings") ?: return@await false
            IntArray(2).also(node::getLocationOnScreen)[0] < startX && !node.isLayoutRequested
        }
        runOnDeviceMain {
            window.setDark(false)
            val light = toolbarArt()
            try {
                window.setDark(true)
                publish()
                val dark = toolbarArt()
                try { assertFalse("Theme rebound the visible toolbar artwork", light.sameAs(dark)) }
                finally { dark.recycle() }
            } finally { light.recycle() }
            val queued = progress(.75f, SavePhase.QUEUED)
            assertSame(slots, checkNotNull(queued.libraryWindow).slots)
            assertFalse("A phase change with identical slots rebinds the scene", pendingProgressPacket())
            val pending = queued.items.single { it.id == "save-job:" + save.id }
            assertEquals(activity.getString(R.string.save_job_progress, activity.getString(R.string.save_job_queued), 75),
                pending.value)
            val failed = progress(.75f, SavePhase.FAILED)
            assertFalse(pendingProgressPacket())
            assertNotSame(slots, checkNotNull(failed.libraryWindow).slots)
            assertTrue(checkNotNull(tag("save-jobs-retry")).isEnabled)
            assertTrue(failed.items.single { it.id == "save-job:" + save.id }.value.isNotBlank())
        }
    }
}
