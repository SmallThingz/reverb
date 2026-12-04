package app.smallthingz.reverb

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.WindowManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Observe the default display area independently of the per-application Activity override. */
internal class RecorderDisplayNightObserver private constructor(private val displayArea: Context) : ComponentCallbacks {
    private val observed = MutableStateFlow(displayArea.resources.configuration.isDisplayDark())
    val dark = observed.asStateFlow()

    fun resample() {
        observed.value = displayArea.resources.configuration.isDisplayDark()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        observed.value = newConfig.isDisplayDark()
    }

    override fun onLowMemory() = Unit

    companion object {
        fun create(context: Context): RecorderDisplayNightObserver? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S_V2) return null
            val display = context.getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
            // Attach to the display area, without attaching an Activity token or adding a window.
            val area = context.createWindowContext(display, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            return RecorderDisplayNightObserver(area).also {
                area.registerComponentCallbacks(it)
                it.resample()
            }
        }
    }
}

private fun Configuration.isDisplayDark(): Boolean =
    uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
