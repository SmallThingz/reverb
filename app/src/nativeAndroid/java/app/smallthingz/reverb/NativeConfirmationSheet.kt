package app.smallthingz.reverb

import android.content.Context
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.annotation.Keep
import kotlin.math.roundToInt

internal data class NativeConfirmationSheet(
    val title: String,
    val message: String,
    val actions: List<NativeItem>,
    val dismissId: String,
    val destructiveId: String? = null,
) {
    fun admits(id: String): Boolean = actions.any { it.id == id && it.enabled }
}

/** Routes window events to the screen that supplied the current sheet. */
@Keep
internal class NativeConfirmationWindow(
    private val activity: ComponentActivity,
    private val dispatch: (String) -> Unit,
) : AutoCloseable {
    private var dialog: ComponentDialog? = null
    private var current: NativeConfirmationSheet? = null
    private var mountedDark = false
    private var mountedWidth = 0

    fun bind(sheet: NativeConfirmationSheet?, dark: Boolean) {
        if (sheet == null) { close(); return }
        val density = activity.resources.displayMetrics.density
        val width = minOf(activity.window.decorView.width.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.widthPixels, (640 * density).roundToInt())
        if (sheet == current && dark == mountedDark && width == mountedWidth) return
        close()
        ReverbAndroidRuntime.ensureLoaded()
        val window = createDialog(activity,
            if (dark) R.style.NativeConfirmationDark else R.style.NativeConfirmationLight,
            R.layout.native_confirmation_sheet, width, R.id.confirm_title, sheet.title,
            R.id.confirm_message, sheet.message)
        dialog = window
        current = sheet
        mountedDark = dark
        mountedWidth = width
        var admitted = false
        fun select(id: String) {
            if (dialog !== window || admitted || !sheet.admits(id)) return
            admitted = true
            dispatch(id)
        }
        sheet.actions.forEachIndexed { index, item ->
            val destructive = item.id == sheet.destructiveId
            val icon = when {
                destructive -> R.drawable.reverb_icon_delete
                sheet.actions.size > 1 && item.id == sheet.dismissId -> R.drawable.reverb_icon_close
                else -> 0
            }
            addAction(window, R.id.confirm_actions, item.label, item.enabled,
                destructive, icon,
                index == sheet.actions.lastIndex, dark, density, View.OnClickListener { select(item.id) })
        }
        layoutActions(window, R.id.confirm_actions, (width - 2 * (24 * density).roundToInt()).coerceAtLeast(1),
            density, activity.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        val dismissible = sheet.admits(sheet.dismissId)
        window.setCancelable(dismissible)
        window.findViewById<View>(R.id.confirm_handle)?.apply {
            isEnabled = dismissible
            setOnClickListener { if (dismissible) window.cancel() }
        }
        window.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (dismissible) window.cancel() }
        })
        window.setOnCancelListener { select(sheet.dismissId) }
        window.show()
    }

    override fun close() {
        val previous = dialog
        dialog = null
        current = null
        previous?.setOnCancelListener(null)
        previous?.dismiss()
    }

    private external fun createDialog(context: Context, theme: Int, layout: Int, width: Int,
        titleId: Int, title: String, messageId: Int, message: String): ComponentDialog
    private external fun addAction(window: ComponentDialog, hostId: Int, label: String, enabled: Boolean,
        destructive: Boolean, icon: Int, primary: Boolean, dark: Boolean, density: Float, listener: View.OnClickListener)
    private external fun layoutActions(window: ComponentDialog, hostId: Int, width: Int, density: Float, rtl: Boolean)
}
