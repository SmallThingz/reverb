package app.smallthingz.reverb

import android.app.Application
import android.os.Bundle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeOnboardingStartupActivityTest {
    @Test fun recreationIgnoresShownPreferenceUntilTheProcessOwnedFinishSettles() = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication()
        val prefs = getRecorderPreferences(app)
        val published = CompletableDeferred<Boolean>()
        val release = CompletableDeferred<Unit>()
        val previous = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val saved = Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "settings")) }
        withTimeout(10_000) {
            assertTrue(processOnboardingFinish.submit({
                try {
                    published.complete(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
                    release.await()
                    false
                } finally {
                    check(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, previous).commit())
                }
            }, {}))
            try {
                assertTrue(published.await())
                assertFalse(isOnboardingPending(app))
                assertEquals(OnboardingFinishState.RUNNING, processOnboardingFinish.state.value)
                val replacement = Robolectric.buildActivity(MainActivity::class.java).create(saved)
                try {
                    val state = Bundle()
                    replacement.saveInstanceState(state)
                    assertEquals(listOf("onboarding"), state.getStringArrayList(NATIVE_ROUTES))
                } finally {
                    replacement.destroy()
                }
            } finally {
                release.complete(Unit)
                processOnboardingFinish.state.first { it == OnboardingFinishState.IDLE }
            }
        }
        Unit
    }
}
