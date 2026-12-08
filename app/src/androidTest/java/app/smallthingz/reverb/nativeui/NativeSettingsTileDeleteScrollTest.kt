package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeConfirmationDialog
import app.smallthingz.nativecomponents.reverb.NativeConfirmationWindow
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentDialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.reverb.*
import java.util.Locale
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSettingsTileDeleteScrollTest {
    private fun withTile(block: (QuickSaveTileOption) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val option = QuickSaveTileOptions.create(context, ReverbService.BufferSlot.LOOPING, 2, QuickSaveUnit.MINUTES)
        try {
            block(option)
        } finally {
            if (option in QuickSaveTileOptions.load(context)) QuickSaveTileOptions.remove(context, option)
        }
    }

    private fun dialog(f: NativeDropdownDeviceFixture): NativeConfirmationDialog? {
        val window = NativeReverbWindow::class.java.getDeclaredField("confirmation").run {
            isAccessible = true
            get(f.renderer) as? NativeConfirmationWindow
        } ?: return null
        return NativeConfirmationWindow::class.java.getDeclaredField("dialog").run {
            isAccessible = true
            get(window) as? NativeConfirmationDialog
        }
    }

    private fun View.descendants(): List<View> = buildList {
        add(this@descendants)
        if (this@descendants is ViewGroup) for (i in 0 until childCount) addAll(getChildAt(i).descendants())
    }

    private fun NativeDropdownDeviceFixture.open(option: QuickSaveTileOption): NativeConfirmationDialog {
        val id = "tile.delete.${option.slot}.${option.revision}"
        await("mounted Delete for test tile") {
            screen.page().items.any { it.id == id && it.enabled } &&
                surface.findViewWithTag<Button>(id)?.isEnabled == true && surface.hasWindowFocus()
        }
        runOnDeviceMain {
            val delete = requireNotNull(surface.findViewWithTag<Button>(id))
            assertEquals(activity.getString(R.string.tiles_ui_delete), delete.contentDescription?.toString())
            assertTrue(delete.performClick())
        }
        await("focused tile deletion prompt") { dialog(this)?.window?.decorView?.hasWindowFocus() == true }
        lateinit var result: NativeConfirmationDialog
        runOnDeviceMain {
            result = requireNotNull(dialog(this))
            assertEquals(option, settingsOwner.quickTileEditorState.deleting?.option)
            assertEquals(activity.getString(R.string.tiles_ui_delete), result.findViewById<TextView>(R.id.confirm_title)!!.text.toString())
            assertEquals(activity.getString(R.string.tiles_ui_delete_confirmation),
                result.findViewById<TextView>(R.id.confirm_message)!!.text.toString())
            assertEquals(listOf(R.string.common_cancel, R.string.tiles_ui_delete).map { activity.getString(it) },
                buttons(result).map { it.text.toString() })
        }
        return result
    }

    private fun buttons(dialog: NativeConfirmationDialog) =
        dialog.findViewById<ViewGroup>(R.id.confirm_actions)!!.descendants().filterIsInstance<Button>()

    private fun tap(view: View, x: Float, y: Float) {
        val start = SystemClock.uptimeMillis()
        for (kind in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), kind, x, y, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun actualTileDeleteCallerScrollsNaturalActionsAndExportsItsRoundedHitShape() = withTile { option ->
        withNativeDropdownDevice {
            val original = Configuration(activity.resources.configuration)
            val density = activity.resources.displayMetrics.density
            try {
                for (rtl in listOf(false, true)) {
                    runOnDeviceMain {
                        val config = Configuration(original).apply {
                            setLayoutDirection(if (rtl) Locale("ar") else Locale.ENGLISH)
                            fontScale = 2f
                        }
                        activity.resources.updateConfiguration(config, null)
                        surface.dispatchConfigurationChanged(config)
                        invalidate()
                    }
                    val shown = open(option)
                    val viewport = requireNotNull(shown.findViewById<ScrollView>(R.id.confirm_surface))
                    val targetHeight = (120 * density).roundToInt()
                    runOnDeviceMain {
                        val window = requireNotNull(shown.window)
                        window.setLayout(window.decorView.width, targetHeight)
                    }
                    await("constrained scrolling delete prompt") {
                        viewport.height in 1..targetHeight && viewport.canScrollVertically(1)
                    }
                    runOnDeviceMain {
                        viewport.scrollTo(0, Int.MAX_VALUE / 2)
                        val children = buttons(shown)
                        children.forEach { assertTrue(it.height >= (48 * density).roundToInt()) }
                        assertEquals(viewport.getChildAt(0).height - viewport.height, viewport.scrollY)
                        val delete = children.last()
                        val visible = Rect()
                        assertTrue(delete.getLocalVisibleRect(visible))
                        assertEquals(Rect(0, 0, delete.width, delete.height), visible)
                        val footer = requireNotNull(shown.findViewById<ViewGroup>(R.id.confirm_actions))
                        if (rtl) assertEquals(0, children.minOf { it.left })
                        else assertEquals(footer.width, children.maxOf { it.right })
                        // Delete has an outside bottom corner in both joined and stacked layouts.
                        val outerX = if (rtl) delete.left + .5f else delete.right - .5f
                        tap(footer, footer.width / 2f, footer.height + 1f)
                        tap(footer, outerX, delete.bottom - .5f)
                    }
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    runOnDeviceMain {
                        assertTrue(shown.isShowing)
                        assertEquals(option, settingsOwner.quickTileEditorState.deleting?.option)
                        val cancel = buttons(shown).first()
                        cancel.requestRectangleOnScreen(Rect(0, 0, cancel.width, cancel.height), true)
                        val footer = requireNotNull(shown.findViewById<ViewGroup>(R.id.confirm_actions))
                        tap(footer, cancel.left + cancel.width / 2f, cancel.top + cancel.height / 2f)
                    }
                    await("center tap cancels and returns to Settings") {
                        !shown.isShowing && settingsOwner.quickTileEditorState.deleting == null && surface.hasWindowFocus()
                    }
                    assertTrue(option in QuickSaveTileOptions.load(activity))
                }
            } finally {
                runOnDeviceMain {
                    activity.resources.updateConfiguration(original, null)
                    surface.dispatchConfigurationChanged(original)
                }
            }
        }
    }

    @Test fun deleteFollowsItsOwnWindowFocusWithoutAnOwnerRebind() = withTile { option ->
        withNativeDropdownDevice {
            val shown = open(option)
            lateinit var target: QuickSettingsTileDeleteTarget
            lateinit var queued: (String) -> Unit
            lateinit var confirmId: String
            lateinit var cover: ComponentDialog
            runOnDeviceMain {
                target = requireNotNull(settingsOwner.quickTileEditorState.deleting)
                confirmId = requireNotNull(screen.page().sheet?.destructiveId)
                queued = requireNotNull(shown.requestAction)
                cover = ComponentDialog(activity).also { it.show() }
            }
            try {
                await("cover owns focus") { cover.window!!.decorView.hasWindowFocus() }
                runOnDeviceMain {
                    assertFalse(shown.window!!.decorView.hasWindowFocus())
                    queued(confirmId)
                    assertFalse(settingsOwner.quickTileEditorState.deletingBusy)
                    assertSame(target, settingsOwner.quickTileEditorState.deleting)
                    assertFalse(buttons(shown).last().isEnabled)
                }
            } finally { runOnDeviceMain { cover.dismiss() } }
            await("original focused Delete recovers") {
                dialog(this) === shown && shown.window!!.decorView.hasWindowFocus() && buttons(shown).last().isEnabled
            }
            runOnDeviceMain {
                assertTrue(buttons(shown).last().performClick())
                assertTrue(settingsOwner.quickTileEditorState.deletingBusy)
                queued(confirmId)
                assertEquals(1, actions.count { it.first == confirmId })
            }
            await("one accepted delete completes") {
                settingsOwner.quickTileEditorState.deleting == null && !settingsOwner.quickTileEditorState.deletingBusy &&
                    QuickSaveTileOptions.options.value?.contains(option) == false
            }
            assertFalse(option in QuickSaveTileOptions.load(activity))
        }
    }

    private class Callbacks(window: NativeConfirmationDialog, cancelId: String) {
        val dismiss = requireNotNull(window.requestCancel)
        private val select = requireNotNull(window.requestAction)
        val cancel = { select(cancelId) }
        fun both() { dismiss(); cancel() }
    }

    @Test fun retainedDismissAndCancelOnlyRetireTheirLiveExactTarget() = withTile { option ->
        lateinit var retired: Callbacks
        withNativeDropdownDevice {
            val first = open(option)
            runOnDeviceMain {
                val state = settingsOwner.quickTileEditorState
                val old = requireNotNull(state.deleting)
                retired = Callbacks(first, requireNotNull(screen.page().sheet).dismissId)
                val reopened = QuickSettingsTileDeleteTarget(old.option, old.editRevision)
                state.deleting = reopened
                retired.both()
                assertSame(reopened, state.deleting)
                settingsOwner.childInteractionChanged()
            }
            await("fresh window for equal-option reopening") {
                val current = dialog(this)
                current != null && current !== first && current.window!!.decorView.hasWindowFocus()
            }
            runOnDeviceMain {
                val state = settingsOwner.quickTileEditorState
                val target = requireNotNull(state.deleting)
                val current = Callbacks(requireNotNull(dialog(this)), requireNotNull(screen.page().sheet).dismissId)
                retired.both()
                assertSame(target, state.deleting)
                state.deletingBusy = true
                current.both()
                assertSame(target, state.deleting)
                assertTrue(state.deletingBusy)
                state.deletingBusy = false
                settingsOwner.childInteractionChanged()
            }
            await("recovered live target before Settings owner retires") {
                val current = dialog(this)
                current != null && current.window!!.decorView.hasWindowFocus() && buttons(current).first().isEnabled
            }
            runOnDeviceMain {
                retired = Callbacks(requireNotNull(dialog(this)), requireNotNull(screen.page().sheet).dismissId)
            }
        }
        withNativeDropdownDevice {
            for (dismiss in listOf(true, false)) {
                val next = open(option)
                runOnDeviceMain {
                    val state = settingsOwner.quickTileEditorState
                    val target = requireNotNull(state.deleting)
                    retired.both()
                    assertSame(target, state.deleting)
                    val live = Callbacks(next, requireNotNull(screen.page().sheet).dismissId)
                    if (dismiss) live.dismiss() else live.cancel()
                    assertNull(state.deleting)
                    assertFalse(state.deletingBusy)
                }
            }
        }
    }
}
