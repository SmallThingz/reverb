package app.smallthingz.reverb

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.annotation.Keep
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** The admitted boot window owns the status surface, including the retained live heading. */
@Keep
internal class BootResumeContentView(context: Context, private val dark: Boolean) : ScrollView(context) {
    private var completed = false

    init {
        isFillViewport = true
        LayoutInflater.from(context).inflate(R.layout.native_boot_status, this, true)
        ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        present()
    }

    fun showSuccess() {
        if (completed) return
        completed = true
        if (isAttachedToWindow) present()
    }

    private fun present() {
        val message = context.getString(if (completed) R.string.boot_resume_success else R.string.boot_resume_in_progress)
        ReverbAndroidRuntime.ensureLoaded()
        render(findViewById(R.id.boot_column), findViewById(R.id.boot_mark),
            findViewById(R.id.boot_heading_host), findViewById(R.id.boot_progress),
            message, completed, resources.displayMetrics.density, dark)
    }

    private external fun render(column: View, mark: View, headingHost: FrameLayout, progress: View,
                                message: String, completed: Boolean, density: Float, dark: Boolean)
}
