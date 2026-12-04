package app.smallthingz.reverb

import android.os.SystemClock
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import androidx.activity.ComponentDialog
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeRendererResourceWindowTest {
    private val field = "resource-row.name-edit"
    private val anchor = "resource-row.open"
    private val slots = List(256) { NativeLibrarySlot(if (it == 0) anchor else "row.$it.open", "library-recording") }
    private val page = NativePage("Library", listOf(
        NativeItem(field, "Name", "partial draft", "edit", editorRestoreKey = "verified/recording/session"),
    ), libraryWindow = NativeLibraryWindow(1L, slots, 0, 1, mapOf(field to 0)) { _, _, _ -> },
        detailTarget = LibraryDetailTarget("resource-row", LibraryDetailMode.RENAME))
    private var publication = page

    private fun read(owner: Any, name: String): Any? =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    private fun install(activity: MainActivity): NativeReverbWindow {
        val routes = read(activity, "routes") as NativeRouteStack
        @Suppress("UNCHECKED_CAST")
        val owners = read(activity, "owners") as MutableMap<String, NativeScreen>
        owners[routes.current]?.stop()
        owners.put("library", object : NativeScreen {
            override fun page() = publication
            override fun action(id: String, value: String) = Unit
        })?.close()
        MainActivity::class.java.getDeclaredField("routes").apply { isAccessible = true }
            .set(activity, NativeRouteStack(false, listOf("home", "library")))
        return (read(activity, "renderer") as NativeReverbWindow).also { publish(activity, it) }
    }

    private fun publish(activity: MainActivity, renderer: NativeReverbWindow) {
        renderer.present("library", publication)
        MainActivity::class.java.getDeclaredField("presented").apply { isAccessible = true }.set(activity, publication)
    }

    private fun await(scenario: ActivityScenario<MainActivity>, label: String, condition: (MainActivity) -> Boolean) {
        val until = SystemClock.uptimeMillis() + 5000
        do {
            var met = false
            scenario.onActivity { met = condition(it) }
            if (met) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < until)
        fail(label)
    }

    @Test fun zeroSizeRetiresSceneAndPositiveSizeRestoresEditorWithoutPagePublication() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var renderer: NativeReverbWindow
            lateinit var root: FrameLayout
            lateinit var oldEditor: EditText
            lateinit var oldScene: View
            scenario.onActivity { renderer = install(it); root = read(it, "root") as FrameLayout }
            await(scenario, "initial measured editor") { (root.findViewWithTag<EditText>(field)?.width ?: 0) > 0 }
            scenario.onActivity {
                oldEditor = root.findViewWithTag(field)
                assertTrue(oldEditor.requestFocusFromTouch())
                oldEditor.setSelection(2, 8)
                for (dark in listOf(true, false)) {
                    renderer.setDark(dark)
                    assertSame(oldEditor, root.findViewWithTag<EditText>(field))
                    assertTrue(oldEditor.isFocused)
                    assertEquals(2, oldEditor.selectionStart)
                    assertEquals(8, oldEditor.selectionEnd)
                }
                oldScene = checkNotNull(renderer.libraryViewport).getChildAt(0)
                assertTrue(oldScene.background is ReverbMaterialBinding)
                root.layoutParams = root.layoutParams.apply { width = 0 }
            }
            await(scenario, "zero-width scene and editor retired") {
                root.width == 0 && renderer.libraryViewport == null && !oldEditor.isAttachedToWindow
            }
            scenario.onActivity {
                assertNull(oldScene.background)
                assertSame(publication, it.nativeScreenPage())
                root.layoutParams = root.layoutParams.apply { width = -1 }
            }
            await(scenario, "same draft restored by layout alone") {
                val editor = root.findViewWithTag<EditText>(field)
                editor != null && editor !== oldEditor && editor.isFocused && editor.text.toString() == "partial draft" &&
                    editor.selectionStart == 2 && editor.selectionEnd == 8
            }
            lateinit var dialog: ComponentDialog
            scenario.onActivity {
                publication = page.copy(sheet = NativeConfirmationSheet("Confirm", "Continue?", listOf(NativeItem("cancel", "Cancel")), "cancel"))
                publish(it, renderer)
                dialog = read(checkNotNull(read(renderer, "confirmation")), "dialog") as ComponentDialog
                assertTrue(dialog.isShowing)
                root.layoutParams = root.layoutParams.apply { height = 0 }
            }
            await(scenario, "zero-height scene retired under visible dialog") { root.height == 0 && renderer.libraryViewport == null }
            scenario.onActivity {
                assertTrue(dialog.isShowing)
                root.layoutParams = root.layoutParams.apply { height = -1 }
            }
            await(scenario, "covered editor remounted") { (root.findViewWithTag<EditText>(field)?.width ?: 0) > 0 }
            scenario.onActivity {
                assertSame(dialog, read(checkNotNull(read(renderer, "confirmation")), "dialog"))
                assertTrue(dialog.isShowing)
                assertSame(publication, read(it, "presented"))
                publication = page
                publish(it, renderer)
            }
            await(scenario, "caller selection restored after the dialog") {
                val editor = root.findViewWithTag<EditText>(field)
                editor != null && editor.isFocused && editor.selectionStart == 2 && editor.selectionEnd == 8
            }
        }
    }

    @Test fun stoppedActivityReleasesMeasuredCatalogEditorMaterialAndTransitionPicture() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var renderer: NativeReverbWindow
            lateinit var scene: View
            lateinit var editor: EditText
            scenario.onActivity { renderer = install(it) }
            await(scenario, "measured, focused Library window") { renderer.libraryViewport?.let { v ->
                v.hasWindowFocus() && v.findViewWithTag<EditText>(field)?.isLaidOut == true
            } == true }
            scenario.onActivity {
                val viewport = checkNotNull(renderer.libraryViewport)
                editor = viewport.findViewWithTag(field)
                assertTrue(editor.requestFocusFromTouch())
                editor.setSelection(1, 7)
                scene = viewport.getChildAt(0)
                assertTrue(scene.background is ReverbMaterialBinding)
                assertEquals(4 * 1024 * 1024, checkNotNull(ReverbMaterialBinding.cachedGrain()).byteCount)
                val catalog = read(renderer, "catalog") as NativeLibraryWindowHost
                assertEquals(slots.size, checkNotNull(catalog.model).slots.size)
                assertEquals(slots.size + 1, (read(catalog, "starts") as IntArray).size)
                val motion = read(it, "motion") as NativeScreenMotion
                motion.startBack("library", BackEventCompat.EDGE_LEFT, .25f)
                assertTrue(read(motion, "source") is android.graphics.Picture)
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity {
                assertFalse(editor.isAttachedToWindow)
                assertNull(scene.background)
                assertEquals(0L, read(renderer, "handle"))
                assertNull(read(renderer, "surface"))
                assertNull(read(renderer, "packet"))
                assertTrue((read(renderer, "items") as List<*>).isEmpty())
                val catalog = read(renderer, "catalog") as NativeLibraryWindowHost
                assertNull(catalog.model)
                assertEquals(0, (read(catalog, "starts") as IntArray).size)
                val motion = read(it, "motion") as NativeScreenMotion
                for (owner in listOf("source", "destination", "home")) assertNull(read(motion, owner))
                val insets = read(it, "insetHost") as NativeWindowInsetsFrame
                assertNull(read(insets, "pageMaterial"))
                assertNull(read(insets, "statusMaterial"))
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            await(scenario, "verified Library editor restored after real Activity restart") {
                val next = renderer.libraryViewport?.findViewWithTag<EditText>(field)
                next != null && next !== editor && next.isFocused && next.selectionStart == 1 && next.selectionEnd == 7
            }
        }
    }
}
