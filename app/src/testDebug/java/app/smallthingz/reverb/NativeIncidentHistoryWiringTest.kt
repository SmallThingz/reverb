package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreen

import android.app.Application
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeIncidentHistoryWiringTest {
    @Test fun reopeningIncidentsKeepsHomesControllerAndOneStoreSubscriptionUntilActivityDestruction() {
        val app: Application = RuntimeEnvironment.getApplication()
        val prefs = getRecorderPreferences(app)
        val previous = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val revisions = RecordingIncidentStore::class.java.getDeclaredField("mutableHistoryRevision")
            .apply { isAccessible = true }.get(RecordingIncidentStore) as MutableStateFlow<*>
        val baseline = revisions.subscriptionCount.value
        assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
        try {
            val lifecycle = Robolectric.buildActivity(MainActivity::class.java).create().start()
            try {
                val activity = lifecycle.get()
                val owners = MainActivity::class.java.getDeclaredField("owners")
                    .apply { isAccessible = true }.get(activity) as Map<*, *>
                val home = owners["home"] as NativeHomeScreen
                fun history(screen: NativeScreen<NativePage>) = screen.javaClass.getDeclaredField("incidents")
                    .apply { isAccessible = true }.get(screen) as NativeIncidentHistory
                val shared = history(home)
                var retired: NativeScreen<NativePage>? = null
                repeat(3) {
                    home.action("nav:incidents", "")
                    val incidents = owners["incidents"] as NativeIncidentsScreen
                    assertNotSame(retired, incidents)
                    assertSame(shared.controller, history(incidents).controller)
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(baseline + 1, revisions.subscriptionCount.value)
                    activity.onBackPressedDispatcher.onBackPressed()
                    shadowOf(Looper.getMainLooper()).idle()
                    assertNull(owners["incidents"])
                    assertSame(home, owners["home"])
                    assertEquals(baseline + 1, revisions.subscriptionCount.value)
                    retired = incidents
                }
            } finally {
                lifecycle.stop().destroy()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(baseline, revisions.subscriptionCount.value)
        } finally {
            assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, previous).commit())
        }
    }
}
