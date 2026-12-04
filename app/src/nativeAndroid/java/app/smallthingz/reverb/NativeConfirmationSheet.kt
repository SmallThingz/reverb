package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Outline
import android.graphics.Rect
import android.view.TouchDelegate
import android.view.ViewOutlineProvider
import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.annotation.Keep
import androidx.lifecycle.Lifecycle
import kotlin.math.roundToInt

internal data class NativeConfirmationSheet(
    val title: String,
    val message: String,
    val actions: List<NativeItem>,
    val dismissId: String,
    val destructiveId: String? = null,
    val animateDismiss: Boolean = false,
) {
    fun admits(id: String): Boolean = actions.any { it.id == id && it.enabled }
}

/** Android routes an outside touch to cancel(). Ask the owner while this window still has focus. */
@Keep
internal class NativeConfirmationDialog(context: Context, theme: Int) : ComponentDialog(context, theme) {
    var focusChanged: ((Boolean) -> Unit)? = null
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focusChanged?.invoke(hasFocus)
    }
    var requestAction: ((String) -> Unit)? = null
    var requestCancel: (() -> Unit)? = null
    override fun cancel() { requestCancel?.invoke() }
}

/** Routes window events to the screen that supplied the current sheet. */
@Keep
internal class NativeConfirmationWindow(
    private val activity: ComponentActivity,
    private val dispatch: (String) -> Boolean,
) : AutoCloseable {
    private var dialog: NativeConfirmationDialog? = null
    private var current: NativeConfirmationSheet? = null
    private var exit: ValueAnimator? = null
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
        val surface = requireNotNull(window.findViewById<View>(R.id.confirm_surface))
        surface.background = ReverbMaterialBinding.windowEdge(surface, dark, false)
        val radius = 28f * density
        surface.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                // Extend the rounded rectangle below the window to keep its bottom edge square.
                outline.setRoundRect(0, 0, view.width, view.height + kotlin.math.ceil(radius).toInt(), radius)
            }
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
                index == sheet.actions.lastIndex, dark, density, View.OnClickListener { window.requestAction?.invoke(item.id) })
        }
        layoutActions(window, R.id.confirm_actions, (width - 2 * (24 * density).roundToInt()).coerceAtLeast(1),
            density, activity.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        mountedDark = dark
        mountedWidth = width
        showMounted(sheet, window)
    }

    /** Native mounting supplies one platform button for each action in model order. */
    internal fun showMounted(sheet: NativeConfirmationSheet, window: NativeConfirmationDialog) {
        dialog = window
        current = sheet
        val footer = requireNotNull(window.findViewById<ViewGroup>(R.id.confirm_actions))
        check(footer.childCount == sheet.actions.size)
        val decor = requireNotNull(window.window).decorView
        fun live(id: String) = dialog === window && current === sheet && sheet.admits(id) &&
            window.isShowing && decor.isAttachedToWindow && decor.isShown &&
            decor.windowVisibility == View.VISIBLE && decor.hasWindowFocus() &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        var dispatching = false
        fun deliver(id: String) {
            if (dispatching || !live(id)) return
            dispatching = true
            try {
                if (dispatch(id) && dialog === window) close()
            } finally {
                dispatching = false
            }
        }

        lateinit var enableActions: () -> Unit
        fun select(id: String) {
            if (dispatching || exit != null || !live(id)) return
            if (!sheet.animateDismiss || id != sheet.dismissId) {
                deliver(id)
                return
            }
            retireActions(window)
            val animation = ValueAnimator.ofFloat(0f, 1f)
            exit = animation
            animation.duration = 180
            animation.addUpdateListener {
                decor.translationY = decor.height * (it.animatedValue as Float)
            }
            animation.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (exit !== animation) return
                    try {
                        deliver(id)
                    } finally {
                        if (dialog === window) {
                            exit = null
                            decor.translationY = 0f
                            enableActions()
                        }
                    }
                }
            })
            animation.start()
        }
        window.requestAction = ::select
        for (i in 0 until footer.childCount) {
            val button = footer.getChildAt(i)
            val ripple = button.background as? android.graphics.drawable.RippleDrawable ?: continue
            val shape = ripple.getDrawable(0) as? android.graphics.drawable.GradientDrawable ?: continue
            val corners = shape.cornerRadii ?: continue
            var rejected = false
            button.setOnTouchListener { view, event ->
                val x = event.x
                val y = event.y
                val left = x < view.width * .5f
                val top = y < view.height * .5f
                val corner = if (top) (if (left) 0 else 1) else (if (left) 3 else 2)
                val r = minOf(corners[2 * corner], view.width * .5f, view.height * .5f)
                val dx = r - (if (left) x else view.width - x)
                val dy = r - (if (top) y else view.height - y)
                val outside = dx > 0 && dy > 0 && dx * dx + dy * dy > r * r
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> rejected = outside
                    android.view.MotionEvent.ACTION_UP -> if (!rejected && outside) {
                        val cancel = android.view.MotionEvent.obtain(event)
                        try {
                            cancel.action = android.view.MotionEvent.ACTION_CANCEL
                            view.onTouchEvent(cancel)
                        } finally { cancel.recycle() }
                        rejected = true
                    }
                }
                rejected
            }
        }
        enableActions = {
            sheet.actions.forEachIndexed { index, item ->
                footer.getChildAt(index).apply {
                    isEnabled = item.enabled
                    if (item.enabled) setOnClickListener { select(item.id) }
                    else setOnClickListener(null)
                    isClickable = item.enabled
                }
            }
        }
        retireActions(window)
        window.focusChanged = { focused ->
            if (focused) enableActions() else {
                exit?.let { animation ->
                    exit = null
                    animation.removeAllListeners()
                    animation.cancel()
                    decor.translationY = 0f
                }
                retireActions(window)
            }
        }
        val dismissible = sheet.admits(sheet.dismissId)
        window.setCancelable(dismissible)
        window.findViewById<View>(R.id.confirm_handle)?.apply {
            isEnabled = dismissible
            val container = parent as ViewGroup
            addOnLayoutChangeListener { handle, _, _, _, _, _, _, _, _ ->
                val hit = Rect()
                handle.getHitRect(hit)
                val minimum = (48 * resources.displayMetrics.density).roundToInt()
                val extra = (minimum - hit.height()).coerceAtLeast(0)
                hit.top -= extra / 2
                hit.bottom += extra - extra / 2
                container.touchDelegate = TouchDelegate(hit, handle)
            }
            setOnClickListener { if (dismissible) window.cancel() }
        }
        window.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (dismissible) window.cancel() }
        })
        window.requestCancel = { select(sheet.dismissId) }
        window.show()
    }

    private fun retireActions(window: NativeConfirmationDialog) {
        val footer = window.findViewById<ViewGroup>(R.id.confirm_actions) ?: return
        for (i in 0 until footer.childCount) footer.getChildAt(i).apply {
            setOnClickListener(null)
            isEnabled = false
            isClickable = false
        }
    }

    override fun close() {
        val previous = dialog
        dialog = null
        current = null
        exit?.apply {
            removeAllListeners()
            removeAllUpdateListeners()
            cancel()
        }
        exit = null
        previous?.let(::retireActions)
        previous?.focusChanged = null
        previous?.requestAction = null
        previous?.requestCancel = null
        previous?.dismiss()
    }

    private external fun createDialog(context: Context, theme: Int, layout: Int, width: Int,
        titleId: Int, title: String, messageId: Int, message: String): NativeConfirmationDialog
    private external fun addAction(window: ComponentDialog, hostId: Int, label: String, enabled: Boolean,
        destructive: Boolean, icon: Int, primary: Boolean, dark: Boolean, density: Float, listener: View.OnClickListener)
    private external fun layoutActions(window: ComponentDialog, hostId: Int, width: Int, density: Float, rtl: Boolean)
}
