package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreen

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSettingsReadingPositionTest {
    private fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            var ready = false
            runOnDeviceMain { ready = condition() }
            if (ready) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError(label)
    }

    private fun <T> field(target: Any, name: String): T = target.javaClass.getDeclaredField(name).run {
        isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (get(target) as T)
    }

    @Test fun gearReopenRestoresSectionAndPixelOffsetAfterHydration() = verifyReopen(false)

    @Test fun hiddenSettingsRecreationRestoresSectionAndPixelOffsetInChangedConfiguration() = verifyReopen(true)

    @Suppress("DEPRECATION")
    private fun verifyReopen(reconfigure: Boolean) {
        val prefs = getRecorderPreferences(InstrumentationRegistry.getInstrumentation().targetContext)
        val onboarding = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var activity: MainActivity
                scenario.onActivity { activity = it }
                val original = Configuration(activity.resources.configuration)
                val offset = 23 // The release saver records physical pixels.
                fun root() = activity.window.decorView
                fun owners() = field<Map<String, NativeScreen<NativePage>>>(activity, "owners")
                fun screen() = owners().getValue("settings") as NativeSettingsScreen
                fun owner() = field<NativeSettingsOwner>(screen(), "owner")
                fun gear() {
                    await("Home gear") {
                        activity.nativeScreenRoute() == "home" && root().hasWindowFocus() &&
                            root().findViewWithTag<View>("nav:settings")?.isEnabled == true
                    }
                    runOnDeviceMain { assertTrue(requireNotNull(root().findViewWithTag<View>("nav:settings")).performClick()) }
                }
                fun heading() = root().findViewWithTag<TextView>("choice.mode")
                fun viewport() = generateSequence(requireNotNull(heading()).parent) { it.parent }.filterIsInstance<ScrollView>().first()
                fun hydrated() = activity.nativeScreenRoute() == "settings" &&
                    activity.nativeScreenPage()?.editorsReady == true && heading()?.height?.let { it > 0 } == true &&
                    !viewport().isLayoutRequested
                fun firstSection(): View {
                    val first = requireNotNull(activity.nativeScreenPage()).items.first {
                        it.id in setOf("restart.battery", "restart.notifications", "restart.warning", "theme")
                    }
                    if (first.id == "theme") return requireNotNull(root().findViewWithTag<TextView>("theme"))
                    val matches = ArrayList<View>()
                    viewport().findViewsWithText(matches, first.label, View.FIND_VIEWS_WITH_TEXT)
                    return matches.filterIsInstance<TextView>().single { it.text.toString().startsWith(first.label) }
                }
                fun y(view: View) = IntArray(2).also(view::getLocationInWindow)[1]
                fun expectedScroll() = y(requireNotNull(heading())) - y(firstSection()) + offset
                fun savedPosition() = screen().readingPositionState()?.getIntArray("settings_position")
                try {
                    gear()
                    await("First hydrated section layout", ::hydrated)
                    lateinit var originalOwner: NativeSettingsOwner
                    lateinit var position: IntArray
                    var headingTextSize = 0f
                    runOnDeviceMain {
                        originalOwner = owner()
                        headingTextSize = requireNotNull(heading()).textSize
                        val index = if (firstSection().tag == "theme") 1 else 2
                        position = intArrayOf(index, offset)
                        viewport().scrollTo(0, expectedScroll())
                        assertEquals(expectedScroll(), viewport().scrollY)
                        assertArrayEquals(position, savedPosition())
                        activity.onBackPressedDispatcher.onBackPressed()
                    }
                    await("Terminal Settings Back") { activity.nativeScreenRoute() == "home" }
                    runOnDeviceMain {
                        assertNull(owners()["settings"])
                        assertTrue(requireNotNull(originalOwner.scope.coroutineContext[Job]).isCancelled)
                        val saved = requireNotNull(field<Bundle>(activity, "pendingState").getBundle("settings"))
                        assertEquals(setOf("settings_position", "settings_position_subject"), saved.keySet())
                        assertEquals("retention", saved.getString("settings_position_subject"))
                        assertArrayEquals(position, saved.getIntArray("settings_position"))
                    }
                    if (reconfigure) {
                        scenario.recreate()
                        scenario.onActivity {
                            activity = it
                            val larger = Configuration(original).apply { fontScale = original.fontScale + .45f }
                            it.resources.updateConfiguration(larger, null)
                            root().dispatchConfigurationChanged(larger)
                        }
                    }
                    runBlocking {
                        processSettingsCommitBarrier.runAcceptedSave {
                            gear()
                            await("Loading reopened Settings") {
                                activity.nativeScreenRoute() == "settings" &&
                                    activity.nativeScreenPage()?.items?.any { it.id == "loading" } == true
                            }
                            runOnDeviceMain {
                                assertFalse(requireNotNull(activity.nativeScreenPage()).editorsReady)
                                assertNotSame(originalOwner, owner())
                                assertNotSame(originalOwner.notificationDurationInteraction, owner().notificationDurationInteraction)
                                assertArrayEquals(position, savedPosition())
                            }
                        }
                    }
                    await("Hydrated viewport at the saved Retention offset") {
                        hydrated() && viewport().scrollY == expectedScroll() && position.contentEquals(savedPosition())
                    }
                    if (reconfigure) runOnDeviceMain {
                        assertTrue("The restored section must use the larger text configuration", requireNotNull(heading()).textSize > headingTextSize)
                    }
                } finally {
                    if (reconfigure) runOnDeviceMain {
                        activity.resources.updateConfiguration(original, null)
                        root().dispatchConfigurationChanged(original)
                    }
                }
            }
        } finally {
            assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, onboarding).commit())
        }
    }

    @Test fun restoredBufferTargetOverridesReadingPositionOnceAfterHydration() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            for (slot in ReverbService.BufferSlot.entries) {
                val placements = mutableListOf<Pair<String, Int>>()
                var opened: NativeSettingsScreen? = null
                try {
                    runBlocking {
                        processSettingsCommitBarrier.runAcceptedSave {
                            scenario.onActivity { activity ->
                                val screen = NativeSettingsScreen(object : NativeScreenHost {
                                    override val activity = activity
                                    override fun invalidate() {}
                                    override fun previewTheme(mode: AppThemeMode?) {}
                                    override fun navigate(route: String) = error("Unexpected navigation to $route")
                                    override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
                                    override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission request")
                                    override fun restoreViewport(rows: List<String>, index: Int, offset: Int) {
                                        placements += rows[index] to offset
                                    }
                                })
                                opened = screen
                                screen.restoreState(Bundle().apply {
                                    putInt("buffer_target", slot.storageCode.toInt())
                                    putIntArray("settings_position", intArrayOf(4, 71))
                                })
                                screen.start()
                                assertFalse(screen.page().editorsReady)
                                assertTrue(placements.isEmpty())
                            }
                        }
                    }
                    val screen = requireNotNull(opened)
                    await("Restored buffer target for $slot") { screen.page().editorsReady }
                    runOnDeviceMain {
                        screen.page()
                        assertEquals(listOf("choice.mode" to 0), placements)
                        assertEquals(-1, screen.saveState().getInt("buffer_target"))
                    }
                } finally {
                    runOnDeviceMain { opened?.close() }
                }
            }
        }
    }
}
