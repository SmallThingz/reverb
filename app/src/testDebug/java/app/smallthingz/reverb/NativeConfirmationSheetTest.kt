package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeConfirmationDialog
import app.smallthingz.nativecomponents.reverb.NativeConfirmationWindow
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NativeConfirmationSheetTest {
    @Test fun routeChangeRetiresTheOldWindowEvenWhenBothPagesPublishEqualSheets() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            val renderer = MainActivity::class.java.getDeclaredField("renderer").run {
                isAccessible = true
                get(activity) as NativeReverbWindow
            }
            val close = NativeItem("error.close", "Close")
            val sheet = NativeConfirmationSheet("Error", "Unavailable", listOf(close), close.id)
            val page = NativePage("Caller", emptyList(), sheet = sheet)
            renderer.present("home", page)
            // Attach a real dialog to the old owner while the unstarted renderer has no JNI viewport.
            val oldOwner = NativeConfirmationWindow(activity, confirmationWindowResources) { fail("Retired dialog delivered an action"); false }
            val oldDialog = NativeConfirmationDialog(activity, R.style.NativeConfirmationLight)
            val ownerField = NativeReverbWindow::class.java.getDeclaredField("confirmation").apply { isAccessible = true }
            val dialogField = NativeConfirmationWindow::class.java.getDeclaredField("dialog").apply { isAccessible = true }
            dialogField.set(oldOwner, oldDialog)
            oldDialog.requestCancel = { fail("Retired cancel callback survived route change") }
            oldDialog.show()
            ownerField.set(renderer, oldOwner)
            renderer.present("library", page.copy(sheet = sheet.copy()))
            assertNull(ownerField.get(renderer))
            assertFalse(oldDialog.isShowing)
            assertNull(oldDialog.requestCancel)
            oldDialog.cancel()
            assertFalse(renderer.consumeConfirmationAction(close.id))
        } finally {
            controller.destroy()
        }
    }

    @Test fun modalDispatchBlocksBackgroundAndRetiresActionsBeforeCallingTheOwner() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).create().get()
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        val confirm = NativeItem("clear.confirm.loop", "Clear buffer")
        val cancel = NativeItem("draft.cancel", "Cancel")
        val sheet = NativeConfirmationSheet("Clear?", "Clears the loop", listOf(cancel, confirm), cancel.id)
        val caller = listOf(NativeItem("nav:library", "Library"), NativeItem("home.record", "Record"))
        val page = NativePage("Home", caller, sheet = sheet)
        val calls = mutableListOf<String>()
        val owner = object : NativeScreen<NativePage> {
            override fun page() = page
            override fun action(id: String, value: String) {
                calls += id
                if (calls.size == 1) assertFalse(activity.dispatchNativeAction(id, value))
            }
        }
        field("started").set(activity, true)
        field("motion").set(activity, NativeScreenMotion(
            activity, R.drawable.reverb_icon_arrow_back, R.drawable.reverb_icon_warning, R.string.back,
        ) { reverbButtonPresentation })
        field("root").set(activity, FrameLayout(activity))
        field("routes").set(activity, NativeRouteStack(false, null))
        @Suppress("UNCHECKED_CAST")
        (field("owners").get(activity) as MutableMap<String, NativeScreen<NativePage>>)["home"] = owner
        field("presented").set(activity, page.copy(sheet = sheet.copy(actions = listOf(cancel, confirm.copy(enabled = false)))))
        for (id in listOf("nav:back", "nav:library", "home.record", confirm.id))
            assertFalse(id, activity.dispatchNativeAction(id, ""))
        assertTrue(calls.isEmpty())
        field("presented").set(activity, page)
        assertFalse(activity.dispatchNativeAction(confirm.id, ""))
        assertFalse(activity.dispatchNativeAction(cancel.id, ""))
        // Model the synchronous delivery scope. The instrumentation test exercises its physical window.
        val renderer = field("renderer").get(activity)
        val permission = NativeReverbWindow::class.java.getDeclaredField("dispatchingConfirmation").apply { isAccessible = true }
        permission.set(renderer, confirm.id)
        assertTrue(activity.dispatchNativeAction(confirm.id, ""))
        assertFalse(activity.dispatchNativeAction(confirm.id, ""))
        assertFalse(activity.dispatchNativeAction(cancel.id, ""))
        assertEquals(listOf(confirm.id), calls)
        assertTrue(field("refreshPending").getBoolean(activity))
        field("presented").set(activity, page.copy(sheet = NativeConfirmationSheet(
            "Error", "Recorder unavailable", listOf(NativeItem("error.close", "Close")), "error.close")))
        assertFalse(activity.dispatchNativeAction(confirm.id, ""))
        assertFalse(activity.dispatchNativeAction("error.close", ""))
        permission.set(renderer, "error.close")
        assertTrue(activity.dispatchNativeAction("error.close", ""))
        assertEquals(listOf(confirm.id, "error.close"), calls)
    }
}
