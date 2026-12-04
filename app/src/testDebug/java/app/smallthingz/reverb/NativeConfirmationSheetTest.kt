package app.smallthingz.reverb

import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NativeConfirmationSheetTest {
    @Test fun modalDispatchBlocksBackgroundAndRetiresActionsBeforeCallingTheOwner() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        val confirm = NativeItem("clear.confirm.loop", "Clear buffer")
        val cancel = NativeItem("draft.cancel", "Cancel")
        val sheet = NativeConfirmationSheet("Clear?", "Clears the loop", listOf(cancel, confirm), cancel.id)
        val caller = listOf(NativeItem("nav:library", "Library"), NativeItem("home.record", "Record"))
        val page = NativePage("Home", caller, sheet = sheet)
        val calls = mutableListOf<String>()
        val owner = object : NativeScreen {
            override fun page() = page
            override fun action(id: String, value: String) {
                calls += id
                if (calls.size == 1) assertFalse(activity.dispatchNativeAction(id, value))
            }
        }
        field("started").set(activity, true)
        field("motion").set(activity, NativeScreenMotion(activity))
        field("root").set(activity, FrameLayout(activity))
        field("routes").set(activity, NativeRouteStack(false, null))
        @Suppress("UNCHECKED_CAST")
        (field("owners").get(activity) as MutableMap<String, NativeScreen>)["home"] = owner
        field("presented").set(activity, page.copy(sheet = sheet.copy(actions = listOf(cancel, confirm.copy(enabled = false)))))
        for (id in listOf("nav:back", "nav:library", "home.record", confirm.id))
            assertFalse(id, activity.dispatchNativeAction(id, ""))
        assertTrue(calls.isEmpty())
        field("presented").set(activity, page)
        assertTrue(activity.dispatchNativeAction(confirm.id, ""))
        assertFalse(activity.dispatchNativeAction(confirm.id, ""))
        assertFalse(activity.dispatchNativeAction(cancel.id, ""))
        assertEquals(listOf(confirm.id), calls)
        assertTrue(field("refreshPending").getBoolean(activity))
        field("presented").set(activity, page.copy(sheet = NativeConfirmationSheet(
            "Error", "Recorder unavailable", listOf(NativeItem("error.close", "Close")), "error.close")))
        assertFalse(activity.dispatchNativeAction(confirm.id, ""))
        assertTrue(activity.dispatchNativeAction("error.close", ""))
        assertEquals(listOf(confirm.id, "error.close"), calls)
    }
}
