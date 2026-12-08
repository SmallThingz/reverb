package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.app.Application
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeActivityLifecycleTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun savedNotice(revision: String): PendingIntent {
        val recording = RecordingEntity(id = "content://provider/document/song", displayName = "song.wav",
            mimeType = "audio/wav", startedAtMillis = 1, durationMillis = 1000, sizeBytes = 2048,
            codecSummary = "PCM", storageType = RecordingStorageType.DOCUMENT,
            directoryId = "content://provider/tree/root", fileIdentity = revision, createdAtMillis = 1)
        return requireNotNull(buildCaptureNotification(app, recording).contentIntent)
    }

    private fun notification(revision: String): Intent {
        savedNotice(revision).send()
        val launch = requireNotNull(shadowOf(app).nextStartedActivity)
        assertEquals(MainActivity::class.java.name, launch.component?.className)
        assertEquals(revision, RecordingPlaybackRequest.consume(Intent(launch))?.fileIdentity)
        return launch
    }

    private fun completeOnboarding() {
        assertTrue(getRecorderPreferences(app).edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
    }

    @Test fun failingScreenStopStillRetiresCoveredHomeRendererAndFrameworkRegistration() {
        completeOnboarding()
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = controller.get()
        val boot = ReflectionHelpers.getStaticField<StartedMainOwners>(BootResumeActivity::class.java, "startedMains")
        val owners = ReflectionHelpers.getField<MutableMap<String, NativeScreen<NativePage>>>(activity, "owners")
        val home = owners.getValue("home") as NativeHomeScreen
        val renderer = ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer")
        val error = IllegalStateException("injected departing screen failure")
        // Arrange the two actual stop owners without acquiring PCM or launching a provider.
        // Only the active Library's failing stop is injected.
        val routes = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes")
        assertTrue(routes.openSavedRecordingLibrary())
        ReflectionHelpers.setField(activity, "coveredHomeRange", home)
        owners["library"] = object : NativeScreen<NativePage> {
            override fun page() = NativePage("Library", emptyList())
            override fun action(id: String, value: String) = Unit
            override fun stop() { throw error }
        }
        try {
            assertTrue(boot.contains(activity))
            assertTrue(ReflectionHelpers.getField<Boolean>(home, "started"))
            assertTrue(ReflectionHelpers.getField<Boolean>(renderer, "started"))
            controller.pause()
            val failure = assertThrows(Throwable::class.java) { controller.stop() }
            assertTrue(generateSequence(failure) { it.cause }.any { it === error })
            assertFalse(boot.contains(activity))
            assertNull(ReflectionHelpers.getField<NativeHomeScreen?>(activity, "coveredHomeRange"))
            assertFalse(ReflectionHelpers.getField<Boolean>(home, "started"))
            assertFalse(ReflectionHelpers.getField<Boolean>(renderer, "started"))
            assertTrue("Activity.onStop must reach the framework superclass", ReflectionHelpers.getField<Boolean>(activity, "mCalled"))
        } finally {
            controller.destroy()
        }
    }

    @Test fun destroyWithdrawsAnOutstandingBootVisibilityRegistration() {
        completeOnboarding()
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = controller.get()
        val boot = ReflectionHelpers.getStaticField<StartedMainOwners>(BootResumeActivity::class.java, "startedMains")
        controller.pause().stop()
        assertFalse(boot.contains(activity))
        BootResumeActivity.mainStarted(activity) { false }
        try {
            controller.destroy()
            assertFalse(boot.contains(activity))
        } finally {
            BootResumeActivity.mainStopped(activity)
        }
    }

    @Test fun replacementAtSameLocationCannotRetargetAnOlderSavedNotification() {
        val first = savedNotice("first")
        val replacement = savedNotice("replacement")
        for ((tap, expected) in listOf(first to "first", replacement to "replacement")) {
            tap.send()
            val launch = requireNotNull(shadowOf(app).nextStartedActivity)
            assertEquals(expected, RecordingPlaybackRequest.consume(launch)?.fileIdentity)
            assertNull(RecordingPlaybackRequest.consume(launch))
        }
    }

    @Test fun coldNotificationOpensLibraryOnFirstResume() {
        completeOnboarding()
        val intent = notification("first")
        val activity = Robolectric.buildActivity(MainActivity::class.java, intent).create().start().resume()
        try {
            val state = Bundle().also { activity.pause().saveInstanceState(it) }
            assertEquals(listOf("home", "library"), state.getStringArrayList(NATIVE_ROUTES))
            assertNull(RecordingPlaybackRequest.consume(activity.get().intent))
        } finally {
            activity.stop().destroy()
        }
    }

    @Test fun warmNotificationOpensLibraryAndRetiresPreviouslyOpenPanels() {
        completeOnboarding()
        val prior = Bundle().apply {
            putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "settings", "about", "incidents"))
        }
        val activity = Robolectric.buildActivity(MainActivity::class.java).create(prior).start().resume()
        activity.newIntent(notification("warm"))
        val state = Bundle().also { activity.pause().saveInstanceState(it) }
        activity.stop().destroy()
        // Back from the recording must not expose a settings draft or a dismissed overlay.
        assertEquals(listOf("home", "library"), state.getStringArrayList(NATIVE_ROUTES))
    }

    @Test fun unfinishedNotificationSurvivesPhysicalStopButExplicitLibraryBackRetiresIt() {
        completeOnboarding()
        val saved = Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "library")) }
        val controller = Robolectric.buildActivity(MainActivity::class.java).create(saved)
        val activity = controller.get()
        val host = MainActivity::class.java.getDeclaredMethod("screenHost", String::class.java)
            .apply { isAccessible = true }.invoke(activity, "library") as NativeScreenHost
        val catalog = CompletableDeferred<List<RecordingEntity>>()
        val owners = ReflectionHelpers.getField<MutableMap<String, NativeScreen<NativePage>>>(activity, "owners")
        val library = NativeLibraryScreen(host, knownRecordings = { emptyList() }, refreshRecordings = { catalog.await() },
            playSaved = { _, _ -> fail("Playback before catalog verification") })
        owners["library"] = library
        val routes = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes")
        fun pending() = ReflectionHelpers.getField<RecordingPlaybackRequest?>(activity, "playbackRequest")
        controller.start().resume()
        try {
            controller.newIntent(notification("old"))
            val oldCompletion = ReflectionHelpers.getField<() -> Unit>(library, "consumed")
            controller.newIntent(notification("latest"))
            val latest = requireNotNull(pending())
            assertEquals("latest", latest.fileIdentity)
            oldCompletion()
            assertEquals(latest, pending())

            controller.pause().stop()
            assertEquals(latest, pending())
            controller.restart().start().resume()
            assertEquals("library", routes.current)
            assertEquals(latest, pending())

            activity.onBackPressedDispatcher.onBackPressed()
            assertEquals("home", routes.current)
            assertNull(pending())
            controller.pause().stop().restart().start().resume()
            assertEquals("home", routes.current)
            assertFalse(owners.containsKey("library"))
        } finally {
            controller.pause().stop().destroy()
            catalog.cancel()
        }
    }

    @Test fun restoredIncidentsSelectionConsumesBackBeforeReturningToItsLibraryCaller() {
        completeOnboarding()
        val history = arrayListOf("home", "library", "incidents")
        val saved = Bundle().apply {
            putStringArrayList(NATIVE_ROUTES, history)
            putBundle(NATIVE_SCREEN_STATES, Bundle().apply {
                putBundle("incidents", Bundle().apply { putBoolean("selecting", true) })
            })
        }
        val first = Robolectric.buildActivity(MainActivity::class.java).create(saved).start().resume()
        first.get().onBackPressedDispatcher.onBackPressed()
        val afterSelection = Bundle().also { first.pause().saveInstanceState(it) }
        first.stop().destroy()
        assertEquals(history, afterSelection.getStringArrayList(NATIVE_ROUTES))
        val incidents = requireNotNull(afterSelection.getBundle(NATIVE_SCREEN_STATES)?.getBundle("incidents"))
        assertFalse(incidents.getBoolean("selecting", true))

        val second = Robolectric.buildActivity(MainActivity::class.java)
            .create(afterSelection).start().restoreInstanceState(afterSelection).resume()
        second.get().onBackPressedDispatcher.onBackPressed()
        val afterPop = Bundle().also { second.pause().saveInstanceState(it) }
        second.stop().destroy()
        assertEquals(listOf("home", "library"), afterPop.getStringArrayList(NATIVE_ROUTES))
        assertFalse(requireNotNull(afterPop.getBundle(NATIVE_SCREEN_STATES)).containsKey("incidents"))
    }

    @Test fun latestTapDuringOnboardingSurvivesRecreationAndOpensAfterCompletion() {
        // SDK 35 queries the primary external directory when onboarding samples all-files access.
        ShadowEnvironment.addExternalDir("onboarding-notification")
        val first = Robolectric.buildActivity(MainActivity::class.java, notification("old")).create().start().resume()
        first.pause().newIntent(notification("latest"))
        val saved = Bundle().also { first.saveInstanceState(it) }
        first.stop().destroy()
        assertEquals(listOf("onboarding"), saved.getStringArrayList(NATIVE_ROUTES))
        val pending = RecordingPlaybackRequest.fromBundle(saved.getBundle("native_saved_recording_playback_request"))
        assertEquals("latest", pending?.fileIdentity)

        val waiting = Robolectric.buildActivity(MainActivity::class.java, notification("stale"))
            .create(saved).start().restoreInstanceState(saved).resume()
        val deferred = Bundle().also { waiting.pause().saveInstanceState(it) }
        waiting.stop().destroy()
        assertEquals(listOf("onboarding"), deferred.getStringArrayList(NATIVE_ROUTES))
        assertEquals(pending, RecordingPlaybackRequest.fromBundle(deferred.getBundle("native_saved_recording_playback_request")))

        completeOnboarding()
        val next = Robolectric.buildActivity(MainActivity::class.java)
            .create(deferred).start().restoreInstanceState(deferred).resume()
        val restored = Bundle().also { next.pause().saveInstanceState(it) }
        next.stop().destroy()
        assertEquals(listOf("home", "library"), restored.getStringArrayList(NATIVE_ROUTES))
    }

    @Test fun recreatedBootWindowCannotClaimEvenALiveLaunch() {
        shadowOf(requireNotNull(app.getSystemService(UserManager::class.java))).setUserUnlocked(true)
        shadowOf(requireNotNull(app.getSystemService(PowerManager::class.java))).setIsInteractive(true)
        shadowOf(requireNotNull(app.getSystemService(KeyguardManager::class.java))).setKeyguardLocked(false)
        var accepted = 0
        BootResumeActivity.launch(app, SystemClock.elapsedRealtime() + 15_000, { true }, { accepted++ }, {})
        shadowOf(Looper.getMainLooper()).idle()
        val intent = requireNotNull(shadowOf(app).nextStartedActivity)
        assertEquals(BootResumeActivity::class.java.name, intent.component?.className)
        val recreated = Robolectric.buildActivity(BootResumeActivity::class.java, intent).create(Bundle())
        assertTrue(recreated.get().isFinishing)
        recreated.destroy()
        val fresh = Robolectric.buildActivity(BootResumeActivity::class.java, intent).create()
        assertFalse(fresh.get().isFinishing)
        fresh.destroy()
        assertEquals(0, accepted)
    }
}
