package app.smallthingz.reverb

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.annotation.RequiresApi
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowUIModeManager

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LaunchThemeModeHostTest {
    @Test @Config(sdk = [28])
    fun skipsUiModeServiceBeforeApi32() {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.UI_MODE_SERVICE) throw AssertionError("Unexpected night-mode service lookup")
                return super.getSystemService(name)
            }
        }

        AppThemeMode.entries.forEach { applyLaunchThemeMode(context, it) }
    }

    @Test @Config(sdk = [35]) @RequiresApi(Build.VERSION_CODES.S)
    fun clearsStaleForcedModeWhenIndependentSystemNightIsUnavailable() {
        val application = RuntimeEnvironment.getApplication()
        val manager = requireNotNull(application.getSystemService(UiModeManager::class.java))
        val shadow = Shadow.extract<ShadowUIModeManager>(manager)
        manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_YES)
        assertEquals(UiModeManager.MODE_NIGHT_YES, shadow.getApplicationNightMode())

        applyLaunchThemeMode(application, AppThemeMode.LIGHT)

        assertEquals(UiModeManager.MODE_NIGHT_AUTO, shadow.getApplicationNightMode())
    }
}
