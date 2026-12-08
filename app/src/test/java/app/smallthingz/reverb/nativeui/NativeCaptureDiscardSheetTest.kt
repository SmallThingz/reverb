package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeConfirmationDialog
import app.smallthingz.nativecomponents.reverb.NativeConfirmationWindow
import app.smallthingz.reverb.confirmationWindowResources
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.os.Bundle
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.Button
import app.smallthingz.reverb.MainActivity
import app.smallthingz.reverb.NATIVE_ROUTES
import app.smallthingz.reverb.NativeConfirmationSheet
import app.smallthingz.reverb.NativeItem
import app.smallthingz.reverb.NativePage
import app.smallthingz.reverb.NativeReverbWindow
import app.smallthingz.reverb.R
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowViewRootImpl
import java.time.Duration
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeCaptureDiscardSheetTest {
    private lateinit var previousFrameDelay: Duration
    private var previousVsyncPaused = false

    @Before fun finiteFrameClock() {
        previousFrameDelay = ShadowChoreographer.getFrameDelay()
        previousVsyncPaused = ShadowChoreographer.isPaused()
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        ShadowChoreographer.setPaused(true)
    }

    @After fun restoreFrameClock() {
        ShadowChoreographer.setFrameDelay(previousFrameDelay)
        ShadowChoreographer.setPaused(previousVsyncPaused)
    }

    @Test fun committedBackRetiresDiscardFooterBeforeExitCompletes() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        val events = mutableListOf<String>()
        var page = NativePage("Capture", emptyList())
        controller.create(Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home")) })
        val clearLabel = activity.getString(R.string.clear_buffer)
        val route = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes").current
        val owners = ReflectionHelpers.getField<MutableMap<String, NativeScreen<NativePage>>>(activity, "owners")
        owners[route] = object : NativeScreen<NativePage> {
            override fun page() = page
            override fun action(id: String, value: String) {
                events.add(id)
                page = page.copy(sheet = null)
            }
        }
        controller.start().resume()
        val renderer = ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer")
        val deliver = renderer.javaClass.getDeclaredMethod("deliverConfirmation",
            NativeConfirmationWindow::class.java, String::class.java, String::class.java).apply { isAccessible = true }
        lateinit var owner: NativeConfirmationWindow
        owner = NativeConfirmationWindow(activity, confirmationWindowResources) { id -> deliver.invoke(renderer, owner, route, id) as Boolean }

        fun advanceFrames(millis: Long) {
            // Native vsync is clock-driven: one large paused-clock jump can coalesce frames.
            // Keep the original time budget while delivering the actual animation frames.
            main.idle()
            var remaining = millis
            while (remaining > 0) {
                val step = minOf(16L, remaining)
                main.idleFor(Duration.ofMillis(step))
                remaining -= step
            }
        }

        fun show(title: Int, confirmId: String): Pair<NativeConfirmationDialog, Button> {
            val sheet = NativeConfirmationSheet(activity.getString(title),
                activity.getString(R.string.clear_buffer_confirmation),
                listOf(NativeItem("draft.cancel", activity.getString(R.string.cancel)), NativeItem(confirmId, clearLabel)),
                "draft.cancel", confirmId, animateDismiss = true)
            page = page.copy(sheet = sheet)
            // Replace only the arm64 mount. Both the focused-window admission and Activity's
            // scoped one-shot result consumption execute their production implementations.
            val dialog = NativeConfirmationDialog(activity, R.style.NativeConfirmationLight)
            dialog.setContentView(R.layout.native_confirmation_sheet)
            val footer = requireNotNull(dialog.findViewById<FrameLayout>(R.id.confirm_actions))
            sheet.actions.forEach { item -> footer.addView(Button(dialog.context).apply { text = item.label }) }
            ReflectionHelpers.setField(renderer, "confirmation", owner)
            ReflectionHelpers.setField(renderer, "route", route)
            ReflectionHelpers.setField(renderer, "sheet", sheet)
            ReflectionHelpers.setField(activity, "presented", page)
            owner.showMounted(sheet, dialog)
            advanceFrames(500)
            val decor = requireNotNull(dialog.window).decorView
            val root = ReflectionHelpers.callInstanceMethod<Any>(decor, "getViewRootImpl")
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
            main.idle()
            assertTrue(decor.hasWindowFocus())
            val confirm = footer.getChildAt(1) as Button
            assertEquals(clearLabel, confirm.text.toString())
            return dialog to confirm
        }

        try {
            for ((title, id) in listOf(R.string.clear_one_shot_title to "clear.confirm.one",
                    R.string.clear_loop_title to "clear.confirm.loop")) {
                val before = events.toList()
                val (dialog, confirm) = show(title, id)
                assertTrue(confirm.isAttachedToWindow && confirm.isShown && confirm.isEnabled)
                assertFalse(activity.dispatchNativeAction(id, ""))
                assertFalse(activity.dispatchNativeAction("nav:back", ""))
                // A revoked owner must leave the same sheet retryable after exit validation.
                ReflectionHelpers.setField(renderer, "confirmation", null)
                dialog.cancel()
                advanceFrames(500)
                assertTrue(dialog.isShowing && confirm.isEnabled)
                assertEquals(before, events)
                ReflectionHelpers.setField(renderer, "confirmation", owner)

                dialog.onBackPressedDispatcher.onBackPressed()
                assertTrue(dialog.isShowing)
                assertFalse(confirm.isEnabled)
                assertFalse(confirm.performClick())
                confirm.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
                assertEquals(before, events)
                advanceFrames(500)
                assertEquals(before + "draft.cancel", events)
                assertFalse(dialog.isShowing)

                val (fresh, activeConfirm) = show(title, id)
                assertTrue(activeConfirm.performClick())
                assertFalse(activeConfirm.performClick())
                assertFalse(fresh.isShowing)
                assertEquals(before + listOf("draft.cancel", id), events)
            }
        } finally {
            owner.close()
            controller.pause().stop().destroy()
        }
    }
}
