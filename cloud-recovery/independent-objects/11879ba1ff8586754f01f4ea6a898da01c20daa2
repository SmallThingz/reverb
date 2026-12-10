package app.smallthingz.reverb

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeRendererLifecycleWindowTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun blockedRenameFocusRetriesOnlyForTheCurrentEditor() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var window: NativeReverbWindow
            lateinit var host: FrameLayout
            lateinit var parked: View
            val row = "recording-a"
            val field = "$row.name-edit"
            val anchor = "$row.open"
            val slots = listOf(NativeLibrarySlot(anchor, "library-recording"))
            val catalog = NativeLibraryWindow(1, slots, 0, 1, mapOf(anchor to 0, field to 0)) { _, _, _ -> }
            val page = NativePage("Library", listOf(
                NativeItem(anchor, "Recording", kind = "library-recording"),
                NativeItem(field, "Name", "draft", "edit", editorRestoreKey = "session-a"),
            ), libraryWindow = catalog, detailTarget = LibraryDetailTarget(row, LibraryDetailMode.RENAME))
            var blocked = 0
            var acquired = 0
            val request = NativeLibraryRenameFocus(field) { focus ->
                focus().also { if (it) acquired++ else blocked++ }
            }
            val opening = page.copy(libraryRenameFocus = request)
            fun await(label: String, condition: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 5000
                do {
                    var met = false
                    scenario.onActivity { met = condition() }
                    if (met) return
                    SystemClock.sleep(16)
                } while (SystemClock.uptimeMillis() < deadline)
                fail(label)
            }

            scenario.onActivity { activity ->
                host = FrameLayout(activity).apply { descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS }
                parked = View(activity).apply { isFocusableInTouchMode = true }
                activity.setContentView(FrameLayout(activity).apply {
                    addView(host, FrameLayout.LayoutParams(-1, -1))
                    addView(parked, FrameLayout.LayoutParams(1, 1))
                })
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { _, _ -> true }
                window.setStarted(true)
                assertTrue(parked.requestFocus())
                window.present("library", opening)
            }
            try {
                await("The mounted editor must attempt focus while its ancestor blocks it") { blocked > 0 }
                scenario.onActivity {
                    assertTrue(parked.isFocused)
                    assertEquals(0, acquired)
                    host.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                    window.present("library", opening)
                }
                await("The same opening request must acquire the mounted editor") {
                    acquired == 1 && host.findViewWithTag<EditText>(field)?.isFocused == true
                }
                scenario.onActivity {
                    assertTrue(parked.requestFocus())
                    window.present("library", opening)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertEquals(1, acquired)
                    assertTrue(parked.isFocused)
                    val revoked = NativeLibraryRenameFocus(field) { error("Queued request outlived the rename session") }
                    window.present("library", page.copy(libraryRenameFocus = revoked))
                    window.present("library", page.copy(detailTarget = null))
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { assertTrue(parked.isFocused) }
            } finally { scenario.onActivity { window.close() } }
        }
    }

    @Test fun verifiedSelectionSurvivesStopCloseAndAnUnhydratedAboutBackdrop() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var window: NativeReverbWindow
            lateinit var frame: FrameLayout
            val ready = NativePage("Library", listOf(NativeItem("old-action", "Name", "draft", "edit",
                editorRestoreKey = "verified-session")))
            val about = NativePage("About", emptyList())
            fun install(activity: ComponentActivity) {
                frame = FrameLayout(activity)
                activity.setContentView(frame)
                val renderer = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { _, _ -> true }
                window = renderer
                activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) = renderer.setStarted(true)
                    override fun onStop(owner: LifecycleOwner) = renderer.setStarted(false)
                    override fun onDestroy(owner: LifecycleOwner) = renderer.close()
                })
            }
            scenario.onActivity { activity -> install(activity); window.present("library", ready) }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                val editor = requireNotNull(frame.findViewWithTag<EditText>("old-action"))
                assertTrue(editor.requestFocusFromTouch())
                editor.setSelection(1, 4)
                window.present("about", about)
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity {
                assertEquals(0, frame.childCount)
                window.present("about", about)
            }
            scenario.recreate()
            scenario.onActivity { activity -> install(activity); window.present("about", about) }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                window.present("library", NativePage("Loading", emptyList(), editorsReady = false))
                assertNull(frame.findViewWithTag<View>("old-action"))
                window.present("library", ready.copy(items = listOf(ready.items.single().copy(id = "new-action"))))
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                val restored = requireNotNull(frame.findViewWithTag<EditText>("new-action"))
                assertTrue(restored.isFocused)
                assertEquals(1, restored.selectionStart)
                assertEquals(4, restored.selectionEnd)
                restored.setSelection(2)
                window.present("library", ready.copy(title = "Updated",
                    items = listOf(ready.items.single().copy(id = "new-action"))))
                assertEquals(2, restored.selectionStart)
            }
        }
    }

    @Test fun resumeBindsAnUnchangedMenuAndRetriesLostAnchorDismissalOnce() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var host: ComponentActivity
            lateinit var row: Button
            lateinit var menu: NativeWindowAnchoredMenu
            val model = NativeAnchoredMenuModel("origin", listOf(NativeItem("choose", "Choose")), "dismiss")
            val calls = mutableListOf<String>()
            var owned = true
            scenario.onActivity { activity ->
                host = activity
                row = Button(activity).apply { text = "Origin" }
                activity.setContentView(row)
                menu = NativeWindowAnchoredMenu(activity, { it == "library" },
                    { view, id -> owned && view === row && id == model.anchorId },
                    { id, _ -> menu.consume(id).also { if (it) calls.add(id) } })
            }
            instrumentation.waitForIdleSync()
            fun panel() = NativeWindowAnchoredMenu::class.java.getDeclaredField("menu").run {
                isAccessible = true
                (get(menu) as? NativeAnchoredMenu)?.panel
            }
            try {
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.onActivity {
                    menu.remember("library", row, model.anchorId, null)
                    menu.publish("library", model)
                    menu.bind(false)
                    assertNull(panel())
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                val deadline = SystemClock.uptimeMillis() + 5000
                var focused = false
                while (!focused && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { focused = panel()?.let { it.isAttachedToWindow && it.hasWindowFocus() } == true }
                    if (!focused) SystemClock.sleep(16)
                }
                assertTrue("The unchanged publication must acquire its popup on resume", focused)
                scenario.onActivity {
                    owned = false
                    menu.bind(false) // Queues the lost-anchor dismiss on the decor.
                    // Move the real registry before that runnable gets the UI thread.
                    (host.lifecycle as androidx.lifecycle.LifecycleRegistry).currentState = Lifecycle.State.STARTED
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertTrue(calls.isEmpty())
                    (host.lifecycle as androidx.lifecycle.LifecycleRegistry).currentState = Lifecycle.State.RESUMED
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertEquals(listOf("dismiss"), calls)
                    assertNull(panel())
                    assertFalse(menu.consume("dismiss"))
                }
            } finally { scenario.onActivity { menu.close() } }
        }
    }
}
