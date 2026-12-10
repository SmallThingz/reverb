package app.smallthingz.reverb

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.annotation.Keep
import androidx.core.view.doOnLayout
import app.smallthingz.reverb.nativeui.ReverbAndroidTypography
import kotlin.math.abs

@Keep
internal class NativeAboutScreen(
    private val host: NativeScreenHost,
    private val dialogFactory: ((Int) -> ComponentDialog)? = null,
) : NativeScreen, View.OnClickListener {
    private val activity get() = host.activity
    private var dialog: ComponentDialog? = null
    private var mountedDark = false
    private var scrollPosition = 0
    private var failed = false
    private val version by lazy {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.packageManager.getPackageInfo(activity.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            activity.packageManager.getPackageInfo(activity.packageName, 0)
        }
        activity.getString(R.string.about_version, info.versionName.orEmpty())
    }

    override fun page() = NativePage(activity.getString(R.string.native_about_title), listOf(
        NativeItem("identity", activity.getString(R.string.app_name), version, kind = "heading"),
        NativeItem("repository", activity.getString(R.string.github_repo), "SmallThingz/reverb"),
        NativeItem("nav:back", activity.getString(R.string.close)),
    ))

    fun mountedCloseControl(): View? = dialog?.takeIf { it.isShowing }?.findViewById(R.id.about_handle)

    private fun newDialog(theme: Int): ComponentDialog {
        ReverbAndroidRuntime.ensureLoaded()
        return createDialog(activity, theme,
            R.layout.native_about_sheet, R.id.about_repository, R.drawable.ic_github,
            activity.getString(R.string.native_about_title),
            activity.getString(R.string.native_about_repository, activity.getString(R.string.github_repo)))
    }

    override fun start() {
        if (dialog != null) return
        mountedDark = host.effectiveDark
        val theme = if (mountedDark) R.style.NativeAboutDark else R.style.NativeAboutLight
        val sheet = dialogFactory?.invoke(theme) ?: newDialog(theme)
        dialog = sheet
        val surface = checkNotNull(sheet.findViewById<ScrollView>(R.id.about_scroll))
        val versionLabel = checkNotNull(sheet.findViewById<TextView>(R.id.about_version))
        versionLabel.text = version
        ReverbAndroidTypography.bindAboutLabels(checkNotNull(sheet.findViewById(R.id.about_name)), versionLabel)
        showError(sheet)
        val shape = surface.background as GradientDrawable
        val radius = requireNotNull(shape.cornerRadii)[4]
        surface.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                // Extend the top corners above the viewport; only the bottom arc clips content.
                outline.setRoundRect(0, -kotlin.math.ceil(radius).toInt(), view.width, view.height, radius)
            }
        }
        applyPalette(sheet, surface)
        surface.doOnLayout { if (dialog === sheet) surface.scrollTo(0, scrollPosition) }
        val handle = checkNotNull(sheet.findViewById<View>(R.id.about_handle))
        handle.setOnClickListener { sheet.cancel() }
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        var startY = 0f
        var dragging = false
        val dragListener = View.OnTouchListener { view, event ->
            // In a constrained viewport the body keeps its platform scrolling gestures.
            if (view === surface && (surface.canScrollVertically(-1) || surface.canScrollVertically(1))) {
                return@OnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    surface.animate().cancel()
                    startY = event.rawY
                    dragging = false
                    view.parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - startY
                    dragging = dragging || abs(dy) > slop
                    if (dragging) surface.translationY = dy.coerceIn(-surface.height.toFloat(), 0f)
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging && view === handle) view.performClick()
                    else if (surface.translationY < -slop) sheet.cancel()
                    else surface.animate().translationY(0f).start()
                }
                MotionEvent.ACTION_CANCEL -> surface.animate().translationY(0f).start()
            }
            true
        }
        surface.setOnTouchListener(dragListener)
        handle.setOnTouchListener(dragListener)
        sheet.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                surface.animate().cancel()
                handleOnBackProgressed(backEvent)
            }
            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                surface.translationY = -surface.height * backEvent.progress
                surface.alpha = 1f - 0.22f * backEvent.progress
            }
            override fun handleOnBackCancelled() {
                surface.animate().translationY(0f).alpha(1f).setDuration(170).start()
            }
            override fun handleOnBackPressed() = sheet.cancel()
        })
        sheet.setOnDismissListener {
            if (dialog === sheet) {
                dialog = null
                activity.onBackPressedDispatcher.onBackPressed()
            }
        }
        sheet.show()
    }

    override fun themeChanged() {
        val sheet = dialog ?: return
        if (!sheet.isShowing || mountedDark == host.effectiveDark) return
        mountedDark = host.effectiveDark
        applyPalette(sheet, checkNotNull(sheet.findViewById(R.id.about_scroll)))
    }

    private fun applyPalette(sheet: ComponentDialog, surface: ScrollView) {
        surface.background = ReverbMaterialBinding.windowEdge(surface, mountedDark, false)
        val theme = if (mountedDark) R.style.NativeAboutDark else R.style.NativeAboutLight
        val context = ContextThemeWrapper(activity, theme)
        val colors = context.obtainStyledAttributes(intArrayOf(android.R.attr.textColorPrimary,
            android.R.attr.textColorSecondary, android.R.attr.colorError))
        try {
            val primary = requireNotNull(colors.getColorStateList(0))
            val secondary = requireNotNull(colors.getColorStateList(1))
            sheet.findViewById<TextView>(R.id.about_name)?.setTextColor(primary)
            sheet.findViewById<TextView>(R.id.about_version)?.setTextColor(secondary)
            sheet.findViewById<TextView>(R.id.about_error)?.setTextColor(requireNotNull(colors.getColorStateList(2)))
            val button = sheet.findViewById<ViewGroup>(R.id.about_repository)?.getChildAt(0) as? TextView
            button?.setTextColor(primary)
            button?.compoundDrawableTintList = primary
            sheet.findViewById<ViewGroup>(R.id.about_handle)?.getChildAt(0)?.backgroundTintList = secondary
        } finally {
            colors.recycle()
        }
    }

    override fun onClick(view: View) {
        if (view.rootView === dialog?.window?.decorView) action("repository", "")
    }

    override fun action(id: String, value: String) {
        val sheet = dialog ?: return
        if (id != "repository") return
        failed = try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/SmallThingz/reverb")))
            false
        } catch (_: RuntimeException) {
            true
        }
        showError(sheet)
    }

    private fun showError(sheet: ComponentDialog) {
        checkNotNull(sheet.findViewById<View>(R.id.about_error)).visibility = if (failed) View.VISIBLE else View.GONE
    }

    override fun back(): Boolean {
        val sheet = dialog ?: return false
        sheet.cancel()
        return true
    }

    private fun rememberScroll() {
        dialog?.findViewById<ScrollView>(R.id.about_scroll)?.takeIf { it.isLaidOut }?.let { scrollPosition = it.scrollY }
    }

    override fun saveState() = Bundle().apply {
        rememberScroll()
        putInt("about_scroll", scrollPosition)
        putBoolean("link_failed", failed)
    }

    override fun restoreState(state: Bundle) {
        scrollPosition = state.getInt("about_scroll").coerceAtLeast(0)
        failed = state.getBoolean("link_failed")
    }

    override fun stop() {
        rememberScroll()
        val sheet = dialog ?: return
        dialog = null
        sheet.setOnDismissListener(null)
        sheet.dismiss()
    }

    override fun close() = stop()

    private external fun createDialog(activity: Context, theme: Int, layout: Int, linkSlot: Int,
        icon: Int, title: String, repository: String): ComponentDialog
}
