package app.smallthingz.reverb

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DebugUiActivitiesTest {
    @Test fun repeatedReadsKeepTokenAndReplacementOrPauseRetiresIt() {
        val registry = DebugUiActivities()
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        registry.onActivityResumed(activity)
        val page = NativePage("Home", emptyList())
        val state = inspectNativePage(page, "home", "Select all")
        val token = registry.observe(state, page).generation
        assertNotNull(token)
        assertEquals(token, registry.observe(state, page).generation)
        val replacement = page.copy()
        val next = registry.observe(state, replacement).generation
        assertNotEquals(token, next)
        registry.onActivityPaused(activity)
        assertNotEquals(next, registry.observe(state, replacement).generation)
        registry.onActivityDestroyed(activity)
        assertNull(registry.observe(state, replacement).generation)
    }
}
