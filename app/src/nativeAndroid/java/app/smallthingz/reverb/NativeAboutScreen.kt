package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding

import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import app.smallthingz.nativecomponents.reverb.AboutRoute
import app.smallthingz.nativecomponents.reverb.DialogFeedbackJni
import app.smallthingz.reverb.nativeui.ReverbAndroidTypography

internal class NativeAboutScreen(
    private val host: NativeScreenHost,
    private val launchIntent: (Intent) -> Unit = host.activity::startActivity,
    private val dialogFactory: ((Int) -> ComponentDialog)? = null,
) : NativeScreen, AboutRoute.Host {
    private val activity get() = host.activity
    private val route = AboutRoute(activity, this, R.style.NativeAboutLight, R.style.NativeAboutDark,
        R.id.about_scroll, R.id.about_name, R.id.about_version, R.id.about_error, R.id.about_repository, R.id.about_handle)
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

    override fun create(theme: Int, click: View.OnClickListener): ComponentDialog {
        dialogFactory?.let { return it(theme) }
        ReverbAndroidRuntime.ensureLoaded()
        return DialogFeedbackJni.createAboutDialog(click, activity, theme,
            R.layout.native_about_sheet, R.id.about_repository, R.drawable.ic_github,
            activity.getString(R.string.native_about_title),
            activity.getString(R.string.native_about_repository, activity.getString(R.string.github_repo)))
    }

    override fun labels(name: TextView, versionLabel: TextView) {
        versionLabel.text = version
        ReverbAndroidTypography.bindAboutLabels(name, versionLabel)
    }
    override fun edge(view: ScrollView, dark: Boolean) = ReverbMaterialBinding.windowEdge(view, dark, false)
    override fun launch(intent: Intent) = launchIntent(intent)
    override fun pop() = activity.onBackPressedDispatcher.onBackPressed()

    override fun backCallbacks(dialog: Dialog, mount: AboutRoute.Mount): Runnable {
        val callback = object : OnBackPressedCallback(true) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) = mount.backStarted(backEvent.progress)
            override fun handleOnBackProgressed(backEvent: BackEventCompat) = mount.backProgress(backEvent.progress)
            override fun handleOnBackCancelled() = mount.backCancelled()
            override fun handleOnBackPressed() = mount.backPressed()
        }
        (dialog as ComponentDialog).onBackPressedDispatcher.addCallback(callback)
        return Runnable(callback::remove)
    }

    fun mountedCloseControl(): View? = route.closeControl()
    override fun start() = route.start(host.effectiveDark)
    override fun themeChanged() = route.theme(host.effectiveDark)
    override fun action(id: String, value: String) { if (id == "repository") route.repository() }
    override fun back() = route.back()
    override fun saveState() = Bundle().also(route::save)
    override fun restoreState(state: Bundle) = route.restore(state)
    override fun stop() = route.stop()
    override fun close() = route.stop()
}
