package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.smallthingz.ui.DisplayAreaNightObserver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "notnight", application = Application::class)
class DisplayAreaNightObserverTest {
    @Test fun callbackSamplesItsArgumentButResampleReadsTheIndependentArea() {
        val app = RuntimeEnvironment.getApplication()
        fun night(config: Configuration) = config.uiMode and Configuration.UI_MODE_NIGHT_MASK
        assertEquals(Configuration.UI_MODE_NIGHT_NO, night(app.resources.configuration))
        val area = app.createConfigurationContext(Configuration().apply {
            uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_DESK
        })
        assertEquals(Configuration.UI_MODE_NIGHT_YES, night(area.resources.configuration))
        // Inject only the already-acquired context; this is not a window factory/registration test.
        val observer = DisplayAreaNightObserver::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(area)
        val values = mutableListOf<Boolean>()
        val subscription = observer.dark.onEach { values.add(it) }.launchIn(CoroutineScope(Dispatchers.Unconfined))
        try {
            assertEquals(listOf(true), values)
            val changed = Configuration(area.resources.configuration).apply {
                uiMode = Configuration.UI_MODE_TYPE_CAR or Configuration.UI_MODE_NIGHT_NO
            }
            observer.onConfigurationChanged(changed)
            assertEquals(false, observer.dark.value)
            changed.fontScale = 1.5f
            observer.onConfigurationChanged(changed)
            assertEquals(listOf(true, false), values)
            observer.resample()
            assertEquals(true, observer.dark.value)
            observer.resample()
            assertEquals(listOf(true, false, true), values)
            assertEquals(Configuration.UI_MODE_NIGHT_NO, night(app.resources.configuration))
        } finally { subscription.cancel() }
    }
}
