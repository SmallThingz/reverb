package app.smallthingz.reverb

import android.app.Application
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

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
