package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import app.smallthingz.reverb.nativeui.OnboardingPermissionStatus
import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeOnboardingPublishedActionsTest {
    @Test fun paintOnlyFormsPreserveRowsWithoutDeliveringBodyOrModalActions() {
        val context = RuntimeEnvironment.getApplication()
        val calls = mutableListOf<String>()
        fun body(collect: Boolean) = NativeFormEntries("page", NativePage, collectActions = collect).apply {
            restartPermission(context, granted = false, ready = true) { calls += "restart" }
            toggle("buffer.one", "One shot", true) { calls += "one:$it" }
            choice("choice", "Choice", true, true) { calls += "choice" }
            edit("edit", "Value", "old") { calls += it }
            interactive(NativeItem("control", "Control")) { calls += it }
            button("disabled", "Disabled", enabled = false) { error("disabled") }
        }
        val current = body(true)
        val paints = listOf(body(false), body(false))
        val items = current.page().items
        assertTrue(items.single { it.id == "permission.OVERLAY" }.enabled)
        assertTrue(items.single { it.id == "buffer.one" }.checked)
        for (form in paints + current) {
            assertEquals(items, form.page().items)
            for (item in items) form.action(item.id, "input:" + item.id)
            if (form !== current) assertTrue(calls.isEmpty())
        }
        assertEquals(listOf("restart", "one:false", "choice", "input:edit", "input:control"), calls)
        calls.clear()
        for (form in listOf(current) + paints) {
            form.confirmation("Confirm", "Message",
                listOf(NativeItem("dismiss", "Dismiss") to { calls.add("dismiss"); Unit }), "dismiss")
        }
        for (form in paints + current) {
            assertEquals(current.page().sheet, form.page().sheet)
            form.action("permission.OVERLAY", "")
            form.action("dismiss", "")
            if (form !== current) assertTrue(calls.isEmpty())
        }
        assertEquals(listOf("dismiss"), calls)
    }

    @Test fun permissionSnapshotsPublishOrderedRowsWithoutRequestingAnything() {
        val context = RuntimeEnvironment.getApplication()
        val missing = OnboardingPermissionStatus(
            microphoneAllowed = false, storageRequired = true, storageAllowed = false,
            recoveryRequired = true, recoveryAllowed = false, notificationPermissionRequired = false,
            notificationsAllowed = false, batteryOptimizationAllowed = false, interactionEnabled = true,
            allFilesAvailable = true, allFilesAllowed = false, overlayAllowed = false)
        fun rows(status: OnboardingPermissionStatus, ready: Boolean = true, collect: Boolean = true) =
            NativeFormEntries("permissions", NativePage, collectActions = collect).apply {
                permissionRows(context, status, ready) { error("Publication must not request $it") }
            }.page().items
        fun ids(items: List<NativeItem>) = items.map { it.id }
        val fixed = listOf("permission.MICROPHONE", "permission.NOTIFICATIONS", "permission.BATTERY", "permission.OVERLAY")
        val all = rows(missing)
        assertEquals(listOf(fixed.first(), "permission.STORAGE", "permission.RECOVERY", "permission.ALL_FILES") +
            fixed.drop(1), ids(all))
        assertEquals(listOf(true, true, true, true, false, true, true), all.map { it.enabled })
        assertTrue(all.subList(1, 4).all { it.value.isEmpty() })
        assertEquals(all, rows(missing, collect = false))
        assertTrue(rows(missing, ready = false).none { it.enabled })

        val preRuntime = rows(missing.copy(notificationsAllowed = true)).single { it.id == "permission.NOTIFICATIONS" }
        assertTrue(!preRuntime.enabled && preRuntime.value == context.getString(R.string.onboarding_allowed))
        val requestable = missing.copy(notificationPermissionRequired = true)
        assertTrue(rows(requestable).single { it.id == "permission.NOTIFICATIONS" }.enabled)
        val granted = requestable.copy(microphoneAllowed = true, storageAllowed = true,
            recoveryAllowed = true, notificationsAllowed = true, batteryOptimizationAllowed = true,
            allFilesAllowed = true, overlayAllowed = true)
        val permanent = fixed.dropLast(1) // granted restart/overlay has no row
        val settled = rows(granted)
        assertEquals(permanent, ids(settled))
        assertTrue(settled.all { !it.enabled && it.value == context.getString(R.string.onboarding_allowed) })
        // All-files also satisfies recovery without a recovery grant. Revoking it must
        // expose just the missing rows again, in publication (not enum ordinal) order.
        assertEquals(permanent, ids(rows(granted.copy(recoveryAllowed = false))))
        assertEquals(listOf(permanent.first(), "permission.RECOVERY", "permission.ALL_FILES") + permanent.drop(1),
            ids(rows(granted.copy(recoveryAllowed = false, allFilesAllowed = false))))
    }
}
