package app.smallthingz.reverb

import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.os.Looper
import android.view.View
import androidx.activity.BackEventCompat
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// Count the calls as well as the live leases. A close/reacquire cycle could otherwise
// return to the same count, and RangeLease.close() deliberately tolerates duplicate calls.
@Implements(PersistentAudioChunkStore::class, isInAndroidSdk = false)
internal class NotificationRangeStoreProbe {
    @RealObject private lateinit var store: PersistentAudioChunkStore
    val acquisitions = AtomicInteger()

    @Implementation
    fun acquireRange(start: Double, end: Double): PersistentAudioChunkStore.RangeLease? {
        val lease: PersistentAudioChunkStore.RangeLease? = Shadow.directlyOn(store, PersistentAudioChunkStore::class.java,
            "acquireRange", ClassParameter.from(Double::class.javaPrimitiveType!!, start),
            ClassParameter.from(Double::class.javaPrimitiveType!!, end))
        if (lease != null) acquisitions.incrementAndGet()
        return lease
    }
}

@Implements(PersistentAudioChunkStore.RangeLease::class, isInAndroidSdk = false)
internal class NotificationRangeLeaseProbe {
    @RealObject private lateinit var lease: PersistentAudioChunkStore.RangeLease
    val releases = AtomicInteger()

    @Implementation
    fun close() {
        Shadow.directlyOn<Void?, PersistentAudioChunkStore.RangeLease>(lease, PersistentAudioChunkStore.RangeLease::class.java, "close")
        releases.incrementAndGet()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ServiceStateOsShadow::class, NotificationRangeStoreProbe::class, NotificationRangeLeaseProbe::class],
    instrumentedPackages = ["app.smallthingz.reverb.PersistentAudioChunkStore"])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeActivityNotificationRangeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun await(description: String, ready: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            main.idleFor(16, TimeUnit.MILLISECONDS)
            if (ready()) return
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        fail("Timed out waiting for " + description)
    }

    private fun tapNotification(controller: ActivityController<MainActivity>, beforeDelivery: () -> Unit = {}) {
        // A saved-recording tap must go through the actual notification PendingIntent.
        val recording = RecordingEntity("content://provider/document/range-notice", "Range notice.wav",
            "audio/wav", 1, 1000, 2048, "PCM", RecordingStorageType.DOCUMENT,
            "content://provider/tree/root", "notice-revision", createdAtMillis = 1)
        requireNotNull(buildCaptureNotification(app, recording).contentIntent).send()
        val launch = requireNotNull(shadowOf(app).nextStartedActivity)
        assertEquals(MainActivity::class.java.name, launch.component?.className)
        assertEquals(recording.fileIdentity, RecordingPlaybackRequest.consume(Intent(launch))?.fileIdentity)
        assertEquals(Lifecycle.State.RESUMED, controller.get().lifecycle.currentState)
        beforeDelivery()
        controller.newIntent(launch)
    }

    @Test fun warmNotificationAndLibraryBackPreserveTheEditedDraftAndOriginalPin() =
        exercise(CoverCase.RETURN)

    @Test fun stoppingActivityWhileLibraryCoversHomeReleasesTheOriginalPinOnce() =
        exercise(CoverCase.STOP)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun libraryBackAfterNotificationAndWindowRefocusDrawsTheCoveredRange() =
        exercise(CoverCase.REFOCUS)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pendingHomeLayoutDeclinesCoveredPreviewAndBackImmediatelyRestoresThePinnedRange() =
        exercise(CoverCase.PENDING_LAYOUT)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun serviceDisconnectRevokesPreviouslyCapturedRangeBeforeLibraryBackWithoutFocusLoss() =
        exercise(CoverCase.DISCONNECT)

    private enum class CoverCase { RETURN, STOP, REFOCUS, PENDING_LAYOUT, DISCONNECT }

    private fun frame(picture: Picture) = Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888).also {
        Canvas(it).drawPicture(picture)
    }

    private fun exercise(scenario: CoverCase) = withHomeCaptureStores(temporary.newFolder()) { service, store ->
        val pcm = ByteArray(8000 * 4 * 2)
        assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
        store.sealActiveChunk()
        val storeProbe = Shadow.extract<NotificationRangeStoreProbe>(store)
        val releaseScope = ReflectionHelpers.getStaticField<CoroutineScope>(
            Class.forName("app.smallthingz.reverb.RecordingSaveNotificationKt"), "backgroundRecordingResultScope")
        val releaseParent = requireNotNull(releaseScope.coroutineContext[Job])
        val existingJobs = releaseParent.children.toSet()
        fun awaitSubmittedReleases() {
            // The owner launches release off main. Drain already-submitted jobs before
            // asserting zero or exactly one call, including duplicate closes queued by destroy.
            val submitted = releaseParent.children.filterNot { it in existingJobs }.toList()
            if (submitted.isNotEmpty()) await("submitted recording result jobs") { submitted.all { it.isCompleted } }
        }
        fun livePins(): Int = synchronized(store) { ReflectionHelpers.getField(store, "activeRangeLeases") }
        assertEquals(0, livePins())
        val prefs = getRecorderPreferences(app)
        val previous = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val application = shadowOf(app)
        val previousConnections = application.boundServiceConnections.toSet()
        val granted = app.checkSelfPermission(RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val intent = Intent(app, ReverbService::class.java)
        application.setComponentNameAndServiceForBindServiceForIntent(intent, ComponentName(app, ReverbService::class.java),
            service.onBind(intent))
        try {
            assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            application.grantPermissions(RECORD_AUDIO)
            val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
            val activity = controller.get()
            var stopped = false
            lateinit var released: NotificationRangeLeaseProbe
            try {
                // The two lease-only cases drive the Activity without requiring native painting.
                val renderer = ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer")
                val renderPreview = scenario != CoverCase.RETURN && scenario != CoverCase.STOP
                if (!renderPreview) {
                    renderer.setStarted(false)
                    ReflectionHelpers.getField<NativeWindowInsetsFrame>(activity, "insetHost").setMaterialTheme(null)
                }
                controller.visible().windowFocusChanged(true)
                fun item(id: String) = activity.nativeScreenPage()?.items?.singleOrNull { it.id == id }
                fun wave() = activity.nativeScreenPage()?.items?.singleOrNull { it.kind == "library-range" }
                await("bound Home recorder with four seconds of PCM") { item("home.range.one")?.enabled == true }
                assertTrue(activity.dispatchNativeAction("home.range.one", ""))
                await("acquired Home range") { wave() != null }
                val slot = requireNotNull(wave()).id
                assertTrue(activity.dispatchNativeAction("range.start", "1.25"))
                assertTrue(activity.dispatchNativeAction("range.end", "3.75"))
                fun edited() = item("range.start")?.value == "1.25" && item("range.end")?.value == "3.75"
                await("edited range endpoints") { edited() }
                val owners = ReflectionHelpers.getField<Map<String, NativeScreen>>(activity, "owners")
                val home = owners.getValue("home") as NativeHomeScreen
                fun currentDraft(): Any? = ReflectionHelpers.getField(home, "draft")
                val draft = requireNotNull(currentDraft())
                val snapshot = ReflectionHelpers.getField<ReverbService.TimelineSnapshot>(draft, "snapshot")
                val lease = ReflectionHelpers.getField<PersistentAudioChunkStore.RangeLease>(snapshot, "lease")
                released = Shadow.extract(lease)
                fun assertPinned() {
                    awaitSubmittedReleases()
                    assertSame(home, owners["home"])
                    assertSame(draft, currentDraft())
                    assertSame(snapshot, ReflectionHelpers.getField<ReverbService.TimelineSnapshot>(draft, "snapshot"))
                    assertEquals(4.0, snapshot.durationSeconds, .0001)
                    assertEquals(1, snapshot.channelCount)
                    assertEquals(1, livePins())
                    assertEquals(1, storeProbe.acquisitions.get())
                    assertEquals(0, released.releases.get())
                }
                assertPinned()
                val motion = ReflectionHelpers.getField<NativeScreenMotion>(activity, "motion")
                if (renderPreview) {
                    await("settled physical range and footer") {
                        val waveView = motion.content.findViewWithTag<View>(slot)
                        val footer = motion.content.findViewWithTag<View>("range.footer")
                        waveView != null && waveView.isLaidOut && waveView.alpha == 1f && footer?.isLaidOut == true &&
                            !motion.content.isLayoutRequested && !motion.moving
                    }
                }
                val page = requireNotNull(activity.nativeScreenPage())
                val homeConnection = if (scenario == CoverCase.DISCONNECT) {
                    application.boundServiceConnections.single {
                        it !in previousConnections && it.javaClass.name.substringBefore('$') == CaptureServiceUiOwner::class.java.name
                    }
                } else null
                val live = if (scenario == CoverCase.REFOCUS) {
                    fun capture() = frame(requireNotNull(renderer.motionPreview("home", page)))
                    val submit = requireNotNull(motion.content.findViewWithTag<View>("range.submit"))
                    val withFooterAction = capture()
                    val alpha = submit.alpha
                    try {
                        submit.alpha = 0f
                        val withoutFooterAction = capture()
                        try {
                            assertFalse("The recorded range contains the visible Export action",
                                withFooterAction.sameAs(withoutFooterAction))
                        } finally { withoutFooterAction.recycle() }
                    } finally { submit.alpha = alpha }
                    withFooterAction
                } else null
                tapNotification(controller) {
                    if (scenario == CoverCase.PENDING_LAYOUT) {
                        assertNotNull(renderer.motionPreview("home", page))
                        assertTrue(motion.hasWindowFocus())
                        motion.content.requestLayout()
                        assertTrue(motion.content.isLayoutRequested)
                    }
                }
                await("notification routed to Library") { activity.nativeScreenRoute() == "library" }
                assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)
                assertPinned()
                if (scenario == CoverCase.STOP) {
                    controller.pause().stop()
                    stopped = true
                } else {
                    if (live != null) {
                        controller.windowFocusChanged(false)
                        controller.windowFocusChanged(true)
                        assertNull(motion.content.findViewWithTag<View>(slot))
                        val event = BackEventCompat(1f, 10f, .25f, BackEventCompat.EDGE_LEFT)
                        activity.onBackPressedDispatcher.dispatchOnBackStarted(event)
                        activity.onBackPressedDispatcher.dispatchOnBackProgressed(event)
                        assertTrue("Back has the real covered destination after focus loss", motion.ownsPanelBack)
                        val destination = requireNotNull(ReflectionHelpers.getField<Picture?>(motion, "destination"))
                        val result = frame(destination)
                        try {
                            assertTrue("The destination includes the same scrolled range and fixed footer", live.sameAs(result))
                        } finally {
                            result.recycle()
                            live.recycle()
                        }
                        val savedPage = home.page()
                        val changed = savedPage.copy(items = savedPage.items.map { row ->
                            if (row.id == "range.end") row.copy(value = "2.00") else row
                        })
                        assertNull(renderer.motionPreview("home", changed))
                        assertNull(motion.content.findViewWithTag<View>(slot))
                        assertPinned()
                    }
                    val negative = scenario == CoverCase.PENDING_LAYOUT || scenario == CoverCase.DISCONNECT
                    if (negative) {
                        assertTrue(motion.hasWindowFocus())
                        assertTrue(owners.getValue("library").previewsRouteBack)
                        assertNull(motion.content.findViewWithTag<View>(slot))
                        assertEquals(slot, requireNotNull(home.coveredRangePreviewPage()).items.single { it.kind == "library-range" }.id)
                        if (homeConnection != null) {
                            assertNotNull("Typed preview exists before service loss", motion.preview("home"))
                            homeConnection.onServiceDisconnected(ComponentName(activity, ReverbService::class.java))
                            await("original lease retired while Library stays in front") {
                                released.releases.get() == 1 && livePins() == 0
                            }
                            assertNull(currentDraft())
                            assertNull(home.coveredRangePreviewPage())
                        } else {
                            assertNull("The pending layout rejected the typed picture", renderer.motionPreview("home", page))
                            assertPinned()
                        }
                        val dispatcher = activity.onBackPressedDispatcher
                        dispatcher.dispatchOnBackStarted(BackEventCompat(1f, 10f, 0f, BackEventCompat.EDGE_LEFT))
                        dispatcher.dispatchOnBackProgressed(BackEventCompat(24f, 10f, .4f, BackEventCompat.EDGE_LEFT))
                        assertFalse("A raw Home picture cannot start this transition", motion.ownsPanelBack)
                        assertNull(ReflectionHelpers.getField<Picture?>(motion, "destination"))
                        assertEquals("library", activity.nativeScreenRoute())
                        assertNull("Activity must decline the covered destination", motion.preview("home"))
                    }
                    activity.onBackPressedDispatcher.onBackPressed()
                    if (negative) {
                        assertFalse("Committed Back presents live Home immediately", motion.moving)
                        assertEquals("home", activity.nativeScreenRoute())
                    }
                    if (scenario == CoverCase.DISCONNECT) {
                        assertNull(wave())
                        assertNull(motion.content.findViewWithTag<View>(slot))
                    } else {
                        await("Back returned to the same Home range") { activity.nativeScreenRoute() == "home" && wave()?.id == slot }
                        assertTrue(edited())
                        assertPinned()
                        assertTrue(activity.dispatchNativeAction("draft.cancel", ""))
                    }
                    if (renderPreview) assertNull(ReflectionHelpers.getField<Any?>(renderer, "coveredHomeRange"))
                }
                await("original lease released") { released.releases.get() == 1 && livePins() == 0 }
                awaitSubmittedReleases()
                assertEquals(1, released.releases.get())
                assertNull(currentDraft())
                assertThrows(IllegalStateException::class.java) { snapshot.channelCount }
            } finally {
                if (!stopped) controller.pause().stop()
                controller.destroy()
            }
            awaitSubmittedReleases()
            assertEquals(1, storeProbe.acquisitions.get())
            assertEquals(1, released.releases.get())
            assertEquals(0, livePins())
        } finally {
            application.setComponentNameAndServiceForBindServiceForIntent(intent, null, null)
            if (!granted) application.denyPermissions(RECORD_AUDIO)
            assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, previous).commit())
        }
    }
}
