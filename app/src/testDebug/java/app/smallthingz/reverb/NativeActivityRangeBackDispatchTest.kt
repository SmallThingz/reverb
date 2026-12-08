package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeHomeRangeBack
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeSource
import app.smallthingz.nativecomponents.reverb.NativeWindowInsetsFrame

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.animation.ValueAnimator
import android.app.Application
import android.graphics.Picture
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeActivityRangeBackDispatchTest {
    private fun withActivity(routes: ArrayList<String> = arrayListOf("home"), animationScale: Float = 0f,
                             block: (MainActivity, FrameLayout, () -> Int, (Boolean) -> Unit) -> Unit) =
        withController(routes, animationScale) { controller, host, delegated ->
            block(controller.get(), host, delegated) { controller.windowFocusChanged(it) }
        }

    private fun withController(routes: ArrayList<String>, animationScale: Float, mountedPanel: Boolean = false,
                               block: (ActivityController<MainActivity>, FrameLayout, () -> Int) -> Unit) {
        val app: Application = RuntimeEnvironment.getApplication()
        val prefs = getRecorderPreferences(app)
        val previous = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val scale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            setScale.invoke(null, animationScale)
            val controller = Robolectric.buildActivity(MainActivity::class.java)
            val activity = controller.get()
            val dispatcher = activity.onBackPressedDispatcher
            var delegated = 0
            dispatcher.addCallback(object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { delegated++ }
            })
            val saved = Bundle().apply { putStringArrayList(NATIVE_ROUTES, routes) }
            controller.create(saved).start().resume()
            try {
                fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
                if (mountedPanel) {
                    controller.visible()
                    val motion = field("motion").get(activity) as NativeScreenMotion
                    awaitPanel(activity, motion, "attached Incidents window") { motion.isAttachedToWindow }
                    controller.windowFocusChanged(true)
                } else {
                    (field("renderer").get(activity) as NativeReverbWindow).setStarted(false)
                    (field("insetHost").get(activity) as NativeWindowInsetsFrame).setMaterialTheme(null)
                    controller.visible().windowFocusChanged(true)
                }
                (field("renderFrame").get(activity) as Runnable).run()
                val host = field("root").get(activity) as FrameLayout
                block(controller, host) { delegated }
            } finally { controller.pause().stop().destroy() }
        } finally {
            try { setScale.invoke(null, scale) } finally {
                assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, previous).commit())
            }
        }
    }

    private fun panelState(activity: MainActivity, motion: NativeScreenMotion): String {
        val routes = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes")
        val owners = ReflectionHelpers.getField<Map<String, NativeScreen<NativePage>>>(activity, "owners")
        val renderer = ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer")
        val destination = ReflectionHelpers.getField<Picture?>(motion, "destination")
        val back = motion.content.findViewWithTag<Button>("back")
        val owner = owners[routes.current]
        val tracked = ReflectionHelpers.getField<NativeScreen<NativePage>?>(activity, "trackedPanel")
        return "routes=${routes.snapshot()} started=${ReflectionHelpers.getField<Boolean>(activity, "started")} " +
            "presented=${ReflectionHelpers.getField<NativePage?>(activity, "presented") != null} " +
            "ownerAllowsBack=${owner?.previewsRouteBack} trackedOwner=${owner != null && tracked === owner} " +
            "rendererStarted=${ReflectionHelpers.getField<Boolean>(renderer, "started")} " +
            "focused=${motion.hasWindowFocus()} viewport=${motion.width}x${motion.height} " +
            "mountedBack=${back?.width}x${back?.height} moving=${motion.moving} " +
            "ownsBack=${motion.ownsPanelBack} destination=${destination?.width}x${destination?.height} " +
            "pose=${ReflectionHelpers.getField<Float>(motion, "pose")}"
    }

    private fun awaitPanel(activity: MainActivity, motion: NativeScreenMotion, expected: String, ready: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(90) {
            if (ready()) return
            main.idleFor(Duration.ofMillis(16))
        }
        assertTrue("Waiting for $expected; ${panelState(activity, motion)}", ready())
    }

    private fun withIncidentsPanel(animationScale: Float,
                                   block: (ActivityController<MainActivity>, NativeScreenMotion, () -> Int) -> Unit) =
        withController(arrayListOf("home", "incidents"), animationScale, mountedPanel = true) { controller, host, delegated ->
            val activity = controller.get()
            val motion = host.parent as NativeScreenMotion
            awaitPanel(activity, motion, "focused, measured Incidents Back button") {
                val back = host.findViewWithTag<Button>("back")
                activity.nativeScreenRoute() == "incidents" && host.hasWindowFocus() && back != null &&
                    back.isAttachedToWindow && back.isShown && back.isEnabled && back.width > 0 && back.height > 0
            }
            // Restoring the stack does not record a prior Home frame. Exercise MainActivity's
            // actual Home preview supplier before starting the gesture on the mounted screen.
            awaitPanel(activity, motion, "Home preview matching the mounted viewport") {
                motion.preview("home")?.let {
                    it.width > 0 && it.height > 0 && it.width == host.width && it.height == host.height
                } == true
            }
            block(controller, motion, delegated)
        }

    private fun firstPanelProgress(activity: MainActivity, motion: NativeScreenMotion, raw: Float): String {
        val dispatcher = activity.onBackPressedDispatcher
        val before = panelState(activity, motion)
        dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT))
        val start = panelState(activity, motion)
        val picture = ReflectionHelpers.getField<Picture?>(motion, "destination")
        dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, raw, BackEventCompat.EDGE_LEFT))
        val evidence = "before: $before; start: $start; progress($raw): ${panelState(activity, motion)}"
        assertTrue(evidence, picture != null && picture.width > 0 && picture.height > 0 && motion.ownsPanelBack)
        return evidence
    }

    private fun waveform(host: FrameLayout) = View(host.context).also {
        host.addView(it, FrameLayout.LayoutParams(120, 60))
        it.layout(0, 0, 120, 60)
    }

    private fun install(activity: MainActivity, range: NativeHomeRangeBack) {
        MainActivity::class.java.getDeclaredField("homeRangeBack").apply { isAccessible = true }.set(activity, range)
    }

    @Test fun failedStartAndBlurConsumeTrackedInvocationBeforeFreshHardwareBack() = withActivity { activity, host, delegated, focus ->
        val dispatcher = activity.onBackPressedDispatcher
        val a = waveform(host)
        val b = waveform(host)
        val events = mutableListOf<String>()
        val source = NativeHomeRangeSource(30f, 40f, 10f, host.windowToken)
        var mounted: Pair<String, View>? = "A" to a
        // Substitute only the renderer/recorder boundary. Activity owns the registered callback.
        val range = NativeHomeRangeBack(host, { mounted }, { id ->
            events += "begin $id"
            source.takeUnless { id == "A" }
        }, { events += "cancel $it" }, { id ->
            events += "commit $id"
            mounted = null
            true
        }, { error("unexpected nonvisual close") })
        install(activity, range)
        val start = BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT)
        dispatcher.dispatchOnBackStarted(start)
        mounted = "B" to b
        dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, .8f, BackEventCompat.EDGE_LEFT))
        dispatcher.onBackPressed()
        assertEquals(listOf("begin A", "cancel A"), events)
        assertEquals(0, delegated())

        dispatcher.dispatchOnBackStarted(start)
        dispatcher.dispatchOnBackCancelled()
        assertEquals(listOf("begin B", "cancel B"), events.takeLast(2))
        dispatcher.dispatchOnBackStarted(start)
        focus(false)
        focus(true)
        val afterBlur = events.toList()
        assertEquals(listOf("begin B", "cancel B"), afterBlur.takeLast(2))
        dispatcher.onBackPressed()
        assertEquals(afterBlur, events)
        assertEquals(0, delegated())

        dispatcher.onBackPressed()
        assertEquals(afterBlur + listOf("begin B", "commit B"), events)
        assertEquals(0, delegated())
        assertFalse(activity.isFinishing)
    }

    @Test fun hardwareTakeoverConsumesLostOrReplacedPairAndDelegatesOnlyForSamePair() = withActivity { activity, host, delegated, _ ->
        val first = "A" to waveform(host)
        val replacement = "B" to waveform(host)
        var mounted: Pair<String, View>? = first
        var afterBegin: Pair<String, View>? = replacement
        val events = mutableListOf<String>()
        install(activity, NativeHomeRangeBack(host, { mounted }, { id ->
            events += "begin $id"
            mounted = afterBegin
            null
        }, { events += "cancel $it" }, { error("unexpected commit") }, { error("unexpected predictive close") }))
        val dispatcher = activity.onBackPressedDispatcher
        dispatcher.onBackPressed()
        assertEquals(replacement, mounted)
        assertEquals(0, delegated())
        mounted = first
        afterBegin = null
        dispatcher.onBackPressed()
        assertNull(mounted)
        assertEquals(0, delegated())
        mounted = replacement
        afterBegin = replacement
        dispatcher.onBackPressed()
        assertEquals(1, delegated())
        assertEquals(listOf("begin A", "cancel A", "begin A", "cancel A", "begin B", "cancel B"), events)
    }

    @Test fun sourceLessPredictiveInvocationClosesOnlyTheContinuouslyAdmittedPair() = withActivity { activity, host, delegated, focus ->
        val first = "A" to waveform(host)
        val replacement = "A" to waveform(host) // Same ID cannot authorize a replacement View.
        var mounted: Pair<String, View>? = first
        val closes = mutableListOf<String>()
        val range = NativeHomeRangeBack(host, { mounted }, { null }, {}, { error("unexpected commit") }, {
            closes += it
            mounted = null
            true
        })
        install(activity, range)
        val dispatcher = activity.onBackPressedDispatcher
        val start = BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT)
        dispatcher.dispatchOnBackStarted(start)
        mounted = replacement
        dispatcher.onBackPressed()
        dispatcher.dispatchOnBackStarted(start)
        mounted = null // Covered at publication, then uncovered before invocation.
        range.refresh()
        mounted = replacement
        dispatcher.onBackPressed()
        dispatcher.dispatchOnBackStarted(start)
        focus(false)
        focus(true)
        dispatcher.onBackPressed()
        dispatcher.dispatchOnBackStarted(start)
        dispatcher.dispatchOnBackCancelled()
        assertTrue(closes.isEmpty())
        dispatcher.dispatchOnBackStarted(start)
        assertTrue(closes.isEmpty())
        dispatcher.onBackPressed()
        assertEquals(listOf("A"), closes)
        assertNull(mounted)
        assertEquals(0, delegated())
    }

    @Test fun genericPanelRetakeAnchorsTheFirstDeliveredProgressDuringRollback() =
        withIncidentsPanel(animationScale = 1f) { controller, motion, delegated ->
            val activity = controller.get()
            val dispatcher = activity.onBackPressedDispatcher
            val pose = NativeScreenMotion::class.java.getDeclaredField("pose").apply { isAccessible = true }
            val animator = NativeScreenMotion::class.java.getDeclaredField("animator").apply { isAccessible = true }
            fun event(raw: Float) = BackEventCompat(0f, 0f, raw, BackEventCompat.EDGE_LEFT)
            assertEquals("incidents", activity.nativeScreenRoute())
            val evidence = firstPanelProgress(activity, motion, .7f)
            assertEquals(evidence, .3f, pose.getFloat(motion), .0001f)
            dispatcher.dispatchOnBackCancelled()
            val rollback = animator.get(motion) as ValueAnimator
            rollback.pause()
            rollback.setCurrentFraction(.5f)
            val held = pose.getFloat(motion)
            assertTrue(held > .3f && held < 1f)
            dispatcher.dispatchOnBackStarted(event(.4f))
            assertNull(animator.get(motion))
            dispatcher.dispatchOnBackProgressed(event(.4f))
            assertEquals(held, pose.getFloat(motion), .0001f)
            dispatcher.dispatchOnBackProgressed(event(.7f))
            assertEquals(held * .5f, pose.getFloat(motion), .0001f)
            dispatcher.dispatchOnBackProgressed(event(.2f))
            assertEquals(1f - (1f - held) * .5f, pose.getFloat(motion), .0001f)
            dispatcher.dispatchOnBackCancelled()
            (animator.get(motion) as ValueAnimator).end()
            assertEquals("incidents", activity.nativeScreenRoute())
            assertEquals(0, delegated())
        }

    @Test fun savedRecordingIntentInvalidatesIncidentsGestureBeforeLibraryReceivesFreshBack() =
        withIncidentsPanel(animationScale = 0f) { controller, motion, delegated ->
            val activity = controller.get()
            val dispatcher = activity.onBackPressedDispatcher
            fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
            val routes = field("routes").get(activity) as NativeRouteStack
            val render = field("renderFrame").get(activity) as Runnable
            assertEquals("incidents", activity.nativeScreenRoute())
            val evidence = firstPanelProgress(activity, motion, .4f)
            assertTrue(evidence, motion.moving)

            // Use the save notification's production intent factory. An uncatalogued recording
            // keeps Library at list level so a fresh hardware Back has an observable route pop.
            val recording = RecordingEntity(id = "content://fixture/document/stale-back",
                displayName = "Saved.wav", mimeType = "audio/wav", startedAtMillis = 1,
                durationMillis = 1000, sizeBytes = 2048, codecSummary = "PCM",
                storageType = RecordingStorageType.DOCUMENT, directoryId = "content://fixture/tree",
                fileIdentity = "saved-revision", createdAtMillis = 1)
            controller.newIntent(RecordingPlaybackRequest.intentFor(activity, recording))
            render.run()
            assertEquals(listOf("home", "library"), routes.snapshot())
            assertEquals("library", activity.nativeScreenRoute())

            dispatcher.onBackPressed()
            assertEquals(listOf("home", "library"), routes.snapshot())
            assertEquals("library", activity.nativeScreenRoute())
            assertFalse(activity.isFinishing)
            assertEquals(0, delegated())

            dispatcher.onBackPressed()
            render.run()
            assertEquals(listOf("home"), routes.snapshot())
            assertEquals("home", activity.nativeScreenRoute())
            assertEquals(0, delegated())
        }
}
