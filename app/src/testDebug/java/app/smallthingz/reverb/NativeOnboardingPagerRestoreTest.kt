package app.smallthingz.reverb

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeOnboardingPagerRestoreTest {
    @Test fun saveBeforeMeasurementPreservesFractionSettledPageAndIndependentVerticalPositions() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val host = object : NativeScreenHost {
            override val activity = controller.get()
            override fun navigate(route: String) = error(route)
            override fun invalidate() {}
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission request")
        }
        fun roundTrip(state: Bundle) = NativeOnboardingScreen(host).use { screen ->
            screen.restoreState(state)
            screen.saveState()
        }
        try {
            for (offset in listOf(-.5f, -.25f, 0f, .25f, .5f)) {
                val saved = Bundle().apply {
                    putInt("step", 0)
                    putBundle("native_onboarding_viewport", Bundle().apply {
                        putInt("page", 1)
                        putFloat("offset", offset)
                        putIntArray("vertical", intArrayOf(13, 0, 291))
                    })
                }
                val next = roundTrip(saved)
                assertEquals(0, next.getInt("step", -1))
                val viewport = requireNotNull(next.getBundle("native_onboarding_viewport"))
                assertEquals(1, viewport.getInt("page", -1))
                assertEquals(offset, viewport.getFloat("offset"), 0f)
                assertArrayEquals(intArrayOf(13, 0, 291), viewport.getIntArray("vertical"))
                saved.remove("step")
                assertEquals(1, roundTrip(saved).getInt("step", -1))
            }
            val old = roundTrip(Bundle().apply { putInt("step", 2) })
            val viewport = requireNotNull(old.getBundle("native_onboarding_viewport"))
            assertEquals(2, viewport.getInt("page", -1))
            assertEquals(0f, viewport.getFloat("offset"), 0f)
        } finally {
            controller.destroy()
        }
    }
}
