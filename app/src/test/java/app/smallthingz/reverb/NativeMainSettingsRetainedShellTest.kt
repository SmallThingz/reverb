package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.animation.ValueAnimator
import android.app.Application
import android.content.Intent
import android.content.ComponentName
import android.content.ServiceConnection
import android.graphics.Picture
import android.os.Bundle
import androidx.activity.BackEventCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SettingsPublicationEnvironmentShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeMainSettingsRetainedShellTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var binder: ReverbService.BackgroundRecorderBinder
    private lateinit var component: ComponentName

    @Before fun registerRecorderBinding() {
        component = ComponentName(app, ReverbService::class.java)
        binder = Robolectric.buildService(ReverbService::class.java).get().BackgroundRecorderBinder()
        shadowOf(app).setComponentNameAndServiceForBindServiceForIntent(Intent().setComponent(component), component, binder)
    }

    @After fun clearRecorderBinding() {
        shadowOf(app).setComponentNameAndServiceForBindServiceForIntent(Intent(app, ReverbService::class.java), null, null)
    }

    private inline fun <reified T> field(target: Any, name: String): T =
        target.javaClass.getDeclaredField(name).run { isAccessible = true; get(target) as T }

    private fun launchSettings() = Robolectric.buildActivity(MainActivity::class.java).apply {
        getRecorderPreferences(RuntimeEnvironment.getApplication()).edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit()
        create(Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "settings")) })
        start()
        resume()
    }

    @Test fun cleanLoadingKeepsMainPredictiveBack() = runBlocking {
        // Replacement Settings must await a previously accepted save before reading its baseline.
        // Hold that production barrier through Back and teardown, including focus-driven frames.
        val previousScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            setScale.invoke(null, 1f)
            processSettingsCommitBarrier.runAcceptedSave { verifyLoadingBack() }
        } finally { setScale.invoke(null, previousScale) }
    }

    private fun verifyLoadingBack() {
        val controller = launchSettings()
        val activity = controller.get()
        try {
            controller.visible().windowFocusChanged(true)
            val routes = field<NativeRouteStack>(activity, "routes")
            val owners = field<Map<String, NativeScreen<NativePage>>>(activity, "owners")
            val screen = owners.getValue("settings") as NativeSettingsScreen
            val owner = field<NativeSettingsOwner>(screen, "owner")
            val activation = owner.state.activation
            val scope = requireNotNull(owner.scope.coroutineContext[Job])
            val page = screen.page()
            assertTrue(field<Job>(owner, "hydrationJob").isActive)
            assertTrue(owner.saveDraft().isEmpty())
            assertTrue(owner.state.hydrationPending)
            assertTrue(page.items.single { it.id == "nav:back" }.enabled)
            assertTrue(screen.previewsRouteBack)
            // Supply the published page and an inert Home picture without mounting the JNI renderer on the host.
            MainActivity::class.java.getDeclaredField("presented").apply { isAccessible = true }.set(activity, page)
            val motion = field<NativeScreenMotion>(activity, "motion")
            motion.preview = { route ->
                assertEquals("home", route)
                Picture().apply { beginRecording(400, 800); endRecording() }
            }
            motion.layout(0, 0, 400, 800)
            val back = activity.onBackPressedDispatcher
            back.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT))
            back.dispatchOnBackProgressed(BackEventCompat(0f, 0f, .5f, BackEventCompat.EDGE_LEFT))
            assertTrue(motion.moving)
            assertEquals(.5f, field<Float>(motion, "pose"), .001f)
            assertSame(activation, owner.state.activation)
            assertEquals("settings", routes.current)
            back.onBackPressed()

            fun assertSettingsStillOwnsBack() {
                assertEquals(listOf("home", "settings"), routes.snapshot())
                assertSame(screen, owners.getValue("settings"))
                assertSame(activation, owner.state.activation)
                assertTrue(owner.ownsHydrationBack)
                assertTrue(scope.isActive)
            }
            assertSettingsStillOwnsBack()
            assertTrue(motion.closingToHome)
            val continuation = requireNotNull(field<ValueAnimator?>(motion, "animator"))
            assertEquals(110L, continuation.duration)
            continuation.currentPlayTime = continuation.duration / 2
            val halfway = field<Float>(motion, "pose")
            assertTrue("The closing panel must still be visible", halfway > 0f && halfway < .5f)
            assertSettingsStillOwnsBack()

            continuation.end()
            assertEquals(0f, field<Float>(motion, "pose"), .001f)
            assertFalse(motion.moving)
            assertEquals(listOf("home"), routes.snapshot())
            assertFalse("settings" in owners)
            assertFalse(owner.acceptsInput(activation))
            assertTrue(scope.isCancelled)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun fixedCloseSequenceRetainsOneShellAndRetiresItsOwnersAtMainTeardown() {
        val controller = launchSettings()
        val activity = controller.get()
        var destroyed = false
        try {
            val owners = field<Map<String, NativeScreen<NativePage>>>(activity, "owners")
            val routes = field<NativeRouteStack>(activity, "routes")
            val renderer = field<NativeReverbWindow>(activity, "renderer")
            val motion = field<NativeScreenMotion>(activity, "motion")
            val hostFactory = MainActivity::class.java.getDeclaredMethod("screenHost", String::class.java)
                .apply { isAccessible = true }
            val jobs = mutableSetOf<Job>()
            val connections = mutableSetOf<ServiceConnection>()
            var observerCount: Int? = null
            repeat(24) { iteration ->
                val screen = owners.getValue("settings") as NativeSettingsScreen
                val owner = field<NativeSettingsOwner>(screen, "owner")
                val activation = owner.state.activation
                val job = requireNotNull(owner.scope.coroutineContext[Job])
                assertTrue(job.isActive && jobs.add(job))
                val binding = field<NativeSettingsServiceBinding>(owner, "serviceBinding")
                val connection = field<ServiceConnection>(binding, "boundConnection")
                assertTrue(connections.add(connection))
                connection.onServiceConnected(component, binder)
                assertSame(binder.service, binding.service)
                assertSame(renderer, field<NativeReverbWindow>(activity, "renderer"))
                screen.page()
                val snapshot = owner.snapshot
                if (iteration == 23) {
                    controller.pause().stop().destroy()
                    destroyed = true
                } else {
                    assertTrue("This shell has no visible transition surface",
                        !motion.hasWindowFocus() || motion.width == 0 || motion.height == 0)
                    activity.onBackPressedDispatcher.onBackPressed()
                    assertFalse(motion.moving)
                    assertNull(field<ValueAnimator?>(motion, "animator"))
                    assertEquals("home", routes.current)
                    assertFalse("Popping the route must retire its owner", "settings" in owners)
                    val observers = (activity.lifecycle as androidx.lifecycle.LifecycleRegistry).observerCount
                    if (observerCount == null) observerCount = observers
                    assertEquals("Popping Settings must not accumulate observers", observerCount, observers as Int?)
                }
                assertTrue(job.isCancelled)
                assertNull(field<Any?>(screen, "picker"))
                assertTrue(field<Boolean>(field<SettingsMoveAvailabilityOwner>(owner, "moveAvailability"), "closed"))
                assertNotSame(activation, owner.state.activation)
                assertTrue(field<Boolean>(screen, "closed"))
                assertNull(field<ServiceConnection?>(binding, "boundConnection"))
                connection.onServiceConnected(component, binder)
                assertNull(binding.service)
                connection.onServiceDisconnected(component)
                owner.navigationAction(activation)
                owner.childInteractionChanged()
                assertFalse(owner.acceptsInput(activation))
                assertSame(snapshot, owner.snapshot)
                if (!destroyed) (hostFactory.invoke(activity, "home") as NativeScreenHost).navigate("settings")
            }
            assertEquals(24, jobs.count { it.isCancelled })
            assertTrue(field<Boolean>(renderer, "closed"))
            assertFalse(motion.moving)
        } finally { if (!destroyed) controller.pause().stop().destroy() }
    }
}
